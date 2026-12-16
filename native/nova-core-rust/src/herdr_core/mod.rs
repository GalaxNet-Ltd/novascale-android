// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0

//! A single Core viewer and inventory subscription over the same authenticated
//! SSH connection. This protocol is independent of the Herdr TUI surface codec.

mod client;
mod inventory;
mod layout;
mod target;
#[cfg(test)]
mod tests;
mod upload;
mod wire;

pub(crate) use target::{Attach, Creation};
pub(crate) use upload::Upload;

use crate::herdr_transport::{consume_preamble, exec_collect};
use crate::model::{Command, CoreEvent, StartRequest};
use crate::session::{EventSender, SessionError, connect_authenticated, emit};
use crate::shell_sessions::quote;
use crate::terminal::TerminalState;
use client::Client;
use russh::{Channel, ChannelMsg, Disconnect};
use std::os::fd::OwnedFd;
use std::sync::{Arc, Mutex, atomic::AtomicU64};
use std::time::Duration;
use tokio::sync::mpsc;
use tokio::time::{sleep_until, timeout};
use tokio_util::sync::CancellationToken;

type Result<T> = std::result::Result<T, SessionError>;
type Bridge = Channel<russh::client::Msg>;

fn valid_path(path: &str) -> bool {
    path.starts_with('/') && (2..4096).contains(&path.len()) && !path.chars().any(char::is_control)
}

fn discovery(path: &str) -> Result<String> {
    // hc is a short executable name. Confirm both its identity and connect
    // subcommand before starting a bridge, including for custom paths.
    let candidates = if path.is_empty() {
        r#""$(command -v herdr-core 2>/dev/null)" "$HOME/.local/bin/herdr-core" /opt/homebrew/bin/herdr-core /usr/local/bin/herdr-core "$HOME/.cargo/bin/herdr-core" "$(command -v hc 2>/dev/null)" "$HOME/.local/bin/hc" /opt/homebrew/bin/hc /usr/local/bin/hc "$HOME/.cargo/bin/hc""#.to_owned()
    } else if valid_path(path) {
        quote(path)
    } else {
        return Err(SessionError::HerdrDiscovery);
    };
    let script = format!(
        r#"for candidate in {candidates}; do
    [ -f "$candidate" ] && [ -x "$candidate" ] || continue
    case "$("$candidate" --version 2>/dev/null)" in 'hc '[0-9]*.[0-9]*.[0-9]*) ;; *) continue;; esac
    case "$("$candidate" connect --help 2>/dev/null)" in *'hc connect [OPTIONS]'*) ;; *) continue;; esac
    printf '\036NOVA_CORE_EXEC_V1\037%s' "$candidate"
    exit 0
done
exit 127"#
    );
    Ok(format!("exec /bin/sh -c {}", quote(&script)))
}

fn bridge_command(bytes: &[u8], configured: &str) -> Result<String> {
    let (banner, path) = std::str::from_utf8(bytes)
        .ok()
        .and_then(|s| s.split_once("\x1eNOVA_CORE_EXEC_V1\x1f"))
        .ok_or(SessionError::HerdrDiscovery)?;
    if banner.len() > 16 * 1024
        || !valid_path(path)
        || (!configured.is_empty() && path != configured)
    {
        return Err(SessionError::HerdrDiscovery);
    }
    Ok(format!(
        "printf '\\036NOVA_HERDR_BRIDGE_V1\\037'; exec {} connect --session default",
        quote(path)
    ))
}

async fn write(channel: &Bridge, bytes: &[u8], cancel: &CancellationToken) -> Result<()> {
    if !bytes.is_empty() {
        // A cancelled write might have sent only a frame prefix. Signal an
        // incomplete stream so cleanup sends no more bytes into that frame.
        tokio::select! {
            _ = cancel.cancelled() => return Err(SessionError::Channel),
            result = timeout(Duration::from_secs(15), channel.data(bytes)) =>
                result.map_err(|_| SessionError::HerdrCoreTimeout)?.map_err(|_| SessionError::Channel)?,
        }
    }
    Ok(())
}

async fn exchange(
    channel: &mut Bridge,
    client: &mut Client,
    uploader: &mut upload::Uploader<'_>,
    commands: &mut mpsc::Receiver<Command>,
    cancel: &CancellationToken,
) -> Result<()> {
    let mut reader = wire::Reader::default();
    let mut preamble = Some(Vec::new());
    let mut out = Vec::new();
    write(channel, &Client::hello(), cancel).await?;
    loop {
        let deadline = client.deadline();
        let hold = client.hold();
        out.clear();
        tokio::select! {
            _ = cancel.cancelled() => return Ok(()),
            _ = sleep_until(deadline) => return Err(SessionError::HerdrCoreTimeout),
            _ = crate::terminal::wait_for_render_hold(hold) => client.tick(),
            receipt = uploader.next() => client.publish("herdr_core_upload_result",receipt),
            command = commands.recv() => match command {
                None | Some(Command::Close) => return Ok(()),
                Some(Command::HerdrCoreUpload{ metadata,fd }) => uploader.start(client,metadata,fd),
                Some(Command::HerdrCoreUploadCancel{request_id}) => uploader.cancel(Some(request_id)),
                Some(command) => {
                    if matches!(command,Command::HerdrCoreAttach(_)|Command::HerdrCoreCreate(_)){
                        uploader.cancel(None);
                    }
                    client.command(command, &mut out)?;
                }
            },
            message = channel.wait() => match message {
                Some(ChannelMsg::Data {data}) => {
                    if let Some(prefix) = preamble.as_mut() {
                        let Some(bytes) = consume_preamble(prefix, &data)? else { continue; };
                        preamble = None;
                        reader.push(&bytes)?;
                    } else {
                        reader.push(&data)?;
                    }
                    while let Some(message) = reader.next()? {
                        client.consume(message, &mut out)?;
                        if out.len() >= 32 * 1024 {
                            write(channel, &out, cancel).await?;
                            out.clear();
                        }
                    }
                }
                // Never feed shell startup diagnostics into the frame decoder.
                Some(ChannelMsg::ExtendedData {..} | ChannelMsg::Success | ChannelMsg::WindowAdjusted {..}) => {}
                _ => return Err(SessionError::Channel),
            }
        }
        write(channel, &out, cancel).await?;
    }
}

pub(crate) async fn run(
    fd: OwnedFd,
    mut request: StartRequest,
    events: EventSender,
    mut commands: mpsc::Receiver<Command>,
    terminal: Arc<Mutex<TerminalState>>,
    epoch: Arc<AtomicU64>,
    cancel: CancellationToken,
) -> Result<()> {
    let probe = discovery(&request.herdr_executable)?;
    let session = tokio::select! {
        _ = cancel.cancelled() => return Ok(()),
        result = connect_authenticated(fd, &mut request, &events) => result?,
    };
    let output = exec_collect(&session, probe, &cancel).await?;
    let bridge = bridge_command(&output, &request.herdr_executable)?;
    let open = async {
        let channel = session
            .channel_open_session()
            .await
            .map_err(|_| SessionError::Channel)?;
        channel
            .exec(true, bridge.as_str())
            .await
            .map_err(|_| SessionError::Channel)?;
        Ok::<_, SessionError>(channel)
    };
    let mut channel = tokio::select! {
        _ = cancel.cancelled() => return Ok(()),
        result = timeout(Duration::from_secs(15), open) => result.map_err(|_| SessionError::HerdrCoreTimeout)??,
    };
    let mut client = Client::new(&request, terminal, epoch, events.clone());
    let result = {
        let mut uploader = upload::Uploader::new(&session, &bridge);
        exchange(
            &mut channel,
            &mut client,
            &mut uploader,
            &mut commands,
            &cancel,
        )
        .await
    };
    let close = client.close();
    // Close only the viewer and subscription. A remote shell belongs to Core.
    let _ = timeout(Duration::from_secs(1), async {
        if result.is_ok() && !close.is_empty() {
            let _ = channel.data(close.as_slice()).await;
        }
        let _ = channel.eof().await;
        let _ = channel.close().await;
        let _ = session
            .disconnect(Disconnect::ByApplication, "", "en")
            .await;
    })
    .await;
    if !cancel.is_cancelled() {
        result?;
    }
    emit(&events, CoreEvent::named("closed"));
    Ok(())
}
