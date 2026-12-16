// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0

//! Single-use SFTP for a Herdr TUI attachment. Raw requests let us specify
//! private permissions at creation and require a successful CLOSE response.

use crate::model::{Command, CoreEvent, StartRequest};
use crate::session::{EventSender, SessionError, connect_authenticated, emit};
use ring::rand::{SecureRandom, SystemRandom};
use russh::Disconnect;
use russh_sftp::client::{RawSftpSession, error::Error};
use russh_sftp::protocol::{FileAttributes, OpenFlags};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{os::fd::OwnedFd, sync::Arc, time::Duration};
use tokio::{
    fs::File,
    io::{AsyncReadExt, AsyncSeekExt},
    sync::mpsc,
    task::JoinSet,
    time::timeout,
};
use tokio_util::sync::CancellationToken;

mod responses;
#[cfg(test)]
mod tests;

const MAX_BYTES: u64 = 64 * 1024 * 1024;
const CHUNK: usize = 32 * 1024;
const MAX_WRITES: usize = 16;
const CLEANUP_TIMEOUT: Duration = Duration::from_secs(2);

#[derive(Debug, Deserialize)]
#[serde(deny_unknown_fields)]
pub(crate) struct HerdrTuiUpload {
    name: String,
    size: u64,
}

impl HerdrTuiUpload {
    pub(crate) fn valid(&self) -> bool {
        self.size <= MAX_BYTES
            && self.name.len() <= 255
            && !self.name.trim().is_empty()
            && !matches!(self.name.as_str(), "." | "..")
            && !self.name.chars().any(|c| {
                c.is_control()
                    || matches!(c, '/' | '\\' | '\u{2028}'..='\u{202e}' | '\u{2066}'..='\u{2069}')
            })
    }

    pub(super) async fn run(
        self,
        fd: OwnedFd,
        mut request: StartRequest,
        events: EventSender,
        mut commands: mpsc::Receiver<Command>,
        cancel: CancellationToken,
    ) -> Result<(), SessionError> {
        let setup = async {
            let session = connect_authenticated(fd, &mut request, &events).await?;
            let channel = session
                .channel_open_session()
                .await
                .map_err(|_| SessionError::Channel)?;
            channel
                .request_subsystem(true, "sftp")
                .await
                .map_err(|_| SessionError::Channel)?;
            let sftp = responses::session(channel.into_stream());
            let version = sftp.init().await.map_err(|_| SessionError::Channel)?;
            if version.version != 3 {
                return Err(SessionError::Channel);
            }
            Ok((session, Arc::new(sftp)))
        };
        let (session, sftp) = tokio::select! {
            biased;
            _ = cancel.cancelled() => return Ok(()),
            result = timeout(Duration::from_secs(45), setup) => result.map_err(|_| SessionError::Channel)??,
        };
        emit(&events, CoreEvent::named("sftp_ready"));
        let command = tokio::select! {
            biased;
            _ = cancel.cancelled() => None,
            result = timeout(Duration::from_secs(15), commands.recv()) => result.ok().flatten(),
        };
        if let Some(Command::HerdrTuiUpload(local)) = command {
            let receipt = self.transfer(&sftp, local, &cancel).await;
            let mut event = CoreEvent::named("herdr_tui_upload");
            event.payload = Some(&receipt);
            emit(&events, event);
        }
        let _ = sftp.close_session();
        let _ = timeout(
            CLEANUP_TIMEOUT,
            session.disconnect(Disconnect::ByApplication, "", "en"),
        )
        .await;
        emit(&events, CoreEvent::named("closed"));
        Ok(())
    }

    async fn transfer(
        &self,
        sftp: &Arc<RawSftpSession>,
        local: OwnedFd,
        cancel: &CancellationToken,
    ) -> Value {
        let mut nonce = [0; 16];
        if SystemRandom::new().fill(&mut nonce).is_err() {
            return json!({"ok":false, "rejected":true});
        }
        let directory = format!("/tmp/novascale-{:032x}", u128::from_be_bytes(nonce));
        let path = format!("{directory}/{}", self.name);
        let mut made_directory = false;
        let mut creation = Creation::Absent;
        let mut handle = None;
        let mut pending = JoinSet::new();
        let upload = async {
            // Never read a provider-owned pipe on a worker. Only accept the exact
            // regular file staged by the app, including a legitimate empty file.
            let mut file = File::from_std(std::fs::File::from(local));
            let info = file.metadata().await?;
            if !self.valid() || !info.is_file() || info.len() != self.size {
                return Err(Error::UnexpectedPacket);
            }
            file.rewind().await?;
            // Allow the bounded MKDIR and OPEN requests to reply even if cancellation
            // arrives in flight. Only an acknowledged creation grants cleanup rights.
            check_active(cancel)?;
            sftp.mkdir(&directory, mode(0o700)).await?;
            made_directory = true;
            check_active(cancel)?;
            if sftp.lstat(&directory).await?.attrs.permissions != Some(0o040700) {
                return Err(Error::UnexpectedPacket);
            }
            check_active(cancel)?;
            creation = Creation::Unconfirmed;
            let flags = OpenFlags::WRITE | OpenFlags::CREATE | OpenFlags::EXCLUDE;
            let opened = match sftp.open(&path, flags, mode(0o600)).await {
                Ok(opened) => opened,
                Err(err) => {
                    if matches!(err, Error::Status(_)) {
                        creation = Creation::Absent;
                    }
                    return Err(err);
                }
            };
            creation = Creation::Owned;
            let remote = handle.insert(opened.handle);
            check_active(cancel)?;
            verify_file(sftp.fstat(&*remote).await?.attrs, 0)?;
            tokio::select! {
                biased;
                _ = cancel.cancelled() => return Err(Error::Timeout),
                result = timeout(Duration::from_secs(120), write_file(
                    sftp, remote, file, self.size, &mut pending,
                )) => result.map_err(|_| Error::Timeout)??,
            }
            sftp.close(handle.take().ok_or(Error::UnexpectedPacket)?)
                .await?;
            verify_file(sftp.lstat(&path).await?.attrs, self.size)?;
            check_active(cancel)
        };
        if upload.await.is_ok() {
            return json!({"ok":true, "path":path, "bytes":self.size});
        }

        pending.shutdown().await;
        if let Some(handle) = handle {
            let _ = timeout(CLEANUP_TIMEOUT, sftp.close(handle)).await;
        }
        let rejected = match creation {
            Creation::Absent => true,
            Creation::Unconfirmed => false,
            Creation::Owned => matches!(
                timeout(CLEANUP_TIMEOUT, sftp.remove(&path)).await,
                Ok(Ok(_))
            ),
        };
        if made_directory {
            let _ = timeout(CLEANUP_TIMEOUT, sftp.rmdir(&directory)).await;
        }
        json!({"ok":false, "rejected":rejected})
    }
}

enum Creation {
    Absent,
    Unconfirmed,
    Owned,
}

fn mode(permissions: u32) -> FileAttributes {
    FileAttributes {
        permissions: Some(permissions),
        ..FileAttributes::empty()
    }
}

fn check_active(cancel: &CancellationToken) -> Result<(), Error> {
    if cancel.is_cancelled() {
        Err(Error::Timeout)
    } else {
        Ok(())
    }
}

fn verify_file(attrs: FileAttributes, size: u64) -> Result<(), Error> {
    if attrs.permissions == Some(0o100600) && attrs.size == Some(size) {
        Ok(())
    } else {
        Err(Error::UnexpectedPacket)
    }
}

// Offset-based writes tolerate response reordering. Keep at most 512 KiB in
// flight and wait for every write acknowledgement before closing the handle.
async fn write_file(
    sftp: &Arc<RawSftpSession>,
    handle: &str,
    mut file: File,
    size: u64,
    pending: &mut JoinSet<Result<(), Error>>,
) -> Result<(), Error> {
    let mut offset = 0;
    while offset < size || !pending.is_empty() {
        if offset == size || pending.len() == MAX_WRITES {
            if let Some(result) = pending.join_next().await {
                result.map_err(|_| Error::UnexpectedPacket)??;
            }
            continue;
        }
        let mut chunk = vec![0; CHUNK.min((size - offset) as usize)];
        file.read_exact(&mut chunk).await?;
        let sftp = sftp.clone();
        let handle = handle.to_owned();
        let start = offset;
        offset += chunk.len() as u64;
        pending.spawn(async move { sftp.write(handle, start, chunk).await.map(|_| ()) });
    }
    if file.read(&mut [0]).await? != 0 {
        return Err(Error::UnexpectedPacket);
    }
    Ok(())
}
