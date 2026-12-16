// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0

//! Independently cancellable, one-shot terminal.put. A dedicated no-PTY exec
//! on the authenticated transport keeps the viewer's credit and keyboard live.
// The final JSON delimiter is withheld until the entire file has been read.

use super::{
    Bridge, Client, Result,
    SessionError::{Channel, HerdrProtocol},
    client::{Body, Reply},
    consume_preamble,
    layout::Layout,
    target::{Attach, valid_folder, valid_id},
    wire, write,
};
use crate::session::HostKeyHandler;
use base64::{Engine, engine::general_purpose::STANDARD};
use russh::{ChannelMsg, client::Handle};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{
    future::{Future, pending},
    io::SeekFrom,
    os::fd::OwnedFd,
    pin::Pin,
    time::Duration,
};
use tokio::{
    fs::File,
    io::{AsyncReadExt, AsyncSeekExt},
    time::timeout,
};
use tokio_util::sync::CancellationToken;

const LIMIT: u64 = 8 * 1024 * 1024;
const CHUNK: usize = 3 * 8192;

#[derive(Debug)]
pub(crate) struct Upload {
    pub target: Attach,
    pub epoch: u64,
    pub request_id: u64,
    name: String,
}

impl Upload {
    pub const METADATA_LIMIT: usize = 8192;

    pub fn parse(json: &str) -> Option<Self> {
        #[derive(Deserialize)]
        #[serde(rename_all = "camelCase", deny_unknown_fields)]
        struct Fields {
            core_id: String,
            terminal_id: String,
            machine_core_id: Option<String>,
            epoch: u64,
            request_id: u64,
            name: String,
        }
        if json.len() > Self::METADATA_LIMIT {
            return None;
        }
        let Fields {
            core_id,
            terminal_id,
            machine_core_id,
            epoch,
            request_id,
            name,
        } = serde_json::from_str(json).ok()?;
        let target = Attach {
            core_id,
            terminal_id,
            machine_core_id,
            epoch,
        };
        if !target.valid()
            || request_id == 0
            || epoch == 0
            || !valid_id(&name)
            || name.len() > 255
            || name.trim().is_empty()
            || matches!(name.as_str(), "." | "..")
            || name.contains(['/', '\\'])
        {
            return None;
        }
        Some(Self {
            target,
            epoch,
            request_id,
            name,
        })
    }
}

pub(super) struct Uploader<'a> {
    session: &'a Handle<HostKeyHandler>,
    exec: &'a str,
    task: Option<Pin<Box<dyn Future<Output = Value> + Send + 'a>>>,
    cancel: CancellationToken,
    id: u64,
}

impl<'a> Uploader<'a> {
    pub fn new(session: &'a Handle<HostKeyHandler>, exec: &'a str) -> Self {
        Self {
            session,
            exec,
            task: None,
            cancel: CancellationToken::new(),
            id: 0,
        }
    }

    pub fn start(&mut self, client: &Client, metadata: Upload, fd: OwnedFd) {
        let id = metadata.request_id;
        if self.task.is_some() || !client.accepts_upload(&metadata) {
            client.publish(
                "herdr_core_upload_result",
                json!({"requestId":id,"ok":false,"error":"unavailable"}),
            );
            return;
        }
        self.id = id;
        self.cancel = CancellationToken::new();
        self.task = Some(Box::pin(transfer(
            self.session,
            self.exec,
            metadata,
            fd,
            self.cancel.clone(),
        )));
    }

    pub fn cancel(&self, id: Option<u64>) {
        if id.is_none_or(|v| v == self.id) {
            self.cancel.cancel();
        }
    }

    pub async fn next(&mut self) -> Value {
        let Some(task) = &mut self.task else {
            return pending().await;
        };
        let result = task.await;
        self.task = None;
        result
    }
}

async fn transfer(
    session: &Handle<HostKeyHandler>,
    exec: &str,
    metadata: Upload,
    fd: OwnedFd,
    cancel: CancellationToken,
) -> Value {
    let request = metadata.request_id;
    let mut opened = None;
    let upload = async {
        let (mut file, size) = staged(fd).await?;
        let channel = opened.insert(session.channel_open_session().await.map_err(|_| Channel)?);
        channel.exec(true, exec).await.map_err(|_| Channel)?;
        write(channel, &Client::hello(), &cancel).await?;
        let mut reader = wire::Reader::default();
        let hello = read_reply(channel, &mut reader, 1).await?;
        if hello.generation != Some(1)
            || hello.framed != Some(true)
            || hello.core.as_ref().map(|c| &c.id) != Some(&metadata.target.core_id)
            || !hello.methods.is_some_and(|m| {
                m.iter().any(|s| s == "terminal.put")
                    && (metadata.target.machine_core_id.is_none()
                        || m.iter().any(|s| s == "machine.list"))
            })
        {
            return Err(HerdrProtocol);
        }
        if metadata.target.machine_core_id.is_some() {
            let mut out = Vec::new();
            wire::rpc(&mut out, 2, "machine.list", json!({}));
            write(channel, &out, &cancel).await?;
            let mut layout = Layout::default();
            layout.apply_machines(
                &metadata.target.core_id,
                read_reply(channel, &mut reader, 2).await?.machines,
            );
            if !layout.owns(&metadata.target) {
                return Err(HerdrProtocol);
            }
        }
        let (prefix, suffix) = envelope(&metadata, size)?;
        write(channel, &prefix, &cancel).await?;
        let mut buffer = vec![0; CHUNK];
        let mut left = size as usize;
        while left > 0 {
            let chunk = &mut buffer[..left.min(CHUNK)];
            file.read_exact(chunk).await.map_err(|_| Channel)?;
            left -= chunk.len();
            write(channel, STANDARD.encode(chunk).as_bytes(), &cancel).await?;
        }
        if file.read(&mut buffer[..1]).await.map_err(|_| Channel)? != 0 || cancel.is_cancelled() {
            return Err(Channel);
        }
        write(channel, suffix, &cancel).await?;
        let receipt = read_reply(channel, &mut reader, 3).await?;
        let path = receipt
            .path
            .filter(|p| valid_folder(p) && p.len() > 1)
            .ok_or(HerdrProtocol)?;
        if receipt.bytes != Some(size) {
            return Err(HerdrProtocol);
        }
        Ok(json!({"requestId":request,"ok":true,"path":path,"bytes":size}))
    };
    let result = tokio::select! {
        biased;
        _=cancel.cancelled()=>None,
        result=timeout(Duration::from_secs(55),upload)=>result.ok().and_then(Result::ok),
    };
    // A partial frame is abandoned with its channel. No retry, implicit paste
    // or invented path if completion or cancellation races with disconnection.
    if let Some(channel) = opened {
        let _ = timeout(Duration::from_secs(1), channel.close()).await;
    }
    if cancel.is_cancelled() {
        return json!({"requestId":request,"ok":false,"error":"cancelled"});
    }
    result.unwrap_or_else(|| json!({"requestId":request,"ok":false,"error":"unconfirmed"}))
}

async fn staged(fd: OwnedFd) -> Result<(File, u64)> {
    let mut file = File::from_std(std::fs::File::from(fd));
    let info = file.metadata().await.map_err(|_| Channel)?;
    // SAF providers may return blocking pipes. Kotlin first stages a regular
    // file in app-private storage; reject any other descriptor before reading.
    if !info.is_file() || info.len() > LIMIT {
        return Err(HerdrProtocol);
    }
    file.seek(SeekFrom::Start(0)).await.map_err(|_| Channel)?;
    Ok((file, info.len()))
}

fn envelope(metadata: &Upload, size: u64) -> Result<(Vec<u8>, &'static [u8])> {
    if size > LIMIT {
        return Err(HerdrProtocol);
    }
    let name = json!(metadata.name);
    let address = json!(metadata.target.wire_address().ok_or(HerdrProtocol)?);
    let prefix = format!(
        r#"{{"jsonrpc":"2.0","id":3,"method":"terminal.put","params":{{"terminal":{address},"name":{name},"data":""#
    );
    let suffix = b"\"}}";
    let len = prefix.len() + (size as usize).div_ceil(3) * 4 + suffix.len();
    let mut frame = vec![0; 5];
    frame.extend_from_slice(&(len as u32).to_le_bytes());
    frame.extend_from_slice(prefix.as_bytes());
    Ok((frame, suffix))
}

async fn read_reply(channel: &mut Bridge, reader: &mut wire::Reader, id: u64) -> Result<Body> {
    let mut preamble = (id == 1).then(Vec::new);
    loop {
        if let Some(frame) = reader.next()? {
            if frame.channel != 0 {
                return Err(HerdrProtocol);
            }
            let reply: Reply = serde_json::from_slice(frame.body).map_err(|_| HerdrProtocol)?;
            if reply.jsonrpc != "2.0" || reply.id != id || reply.error.is_some() {
                return Err(HerdrProtocol);
            }
            return reply.result.ok_or(HerdrProtocol);
        }
        match channel.wait().await {
            Some(ChannelMsg::Data { data }) => {
                if let Some(prefix) = preamble.as_mut() {
                    let Some(bytes) = consume_preamble(prefix, &data)? else {
                        continue;
                    };
                    preamble = None;
                    reader.push(&bytes)?;
                } else {
                    reader.push(&data)?;
                }
            }
            Some(
                ChannelMsg::Success
                | ChannelMsg::ExtendedData { .. }
                | ChannelMsg::WindowAdjusted { .. },
            ) => {}
            _ => return Err(Channel),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn untrusted_file_names_are_data_and_address_is_bound_to_owner() {
        let meta = json!({"coreId":"gateway","terminalId":"box/t2","machineCoreId":"registered",
            "epoch":4,"requestId":7,"name":"a\"b.png"});
        let upload = Upload::parse(&meta.to_string()).unwrap();
        for size in [0, 1, 3, CHUNK, CHUNK + 1] {
            let (mut frame, suffix) = envelope(&upload, size as u64).unwrap();
            let bytes = vec![b'x'; size];
            for piece in bytes.chunks(CHUNK) {
                frame.extend_from_slice(STANDARD.encode(piece).as_bytes());
            }
            frame.extend_from_slice(suffix);
            assert_eq!(
                u32::from_le_bytes(frame[5..9].try_into().unwrap()) as usize,
                frame.len() - 9
            );
            let request: Value = serde_json::from_slice(&frame[9..]).unwrap();
            assert_eq!(request["method"], "terminal.put");
            assert_eq!(
                request["params"],
                json!({"terminal":"registered/t2","name":"a\"b.png","data":STANDARD.encode(bytes)})
            );
        }
        assert!(envelope(&upload, LIMIT + 1).is_err());
        for (key, value) in [
            ("name", json!(".")),
            ("name", json!("..")),
            ("name", json!("a/b")),
            ("name", json!("a\\b")),
            ("name", json!("foo\nbar")),
            ("name", json!("🚀".repeat(64))),
            ("epoch", json!(0)),
            ("requestId", json!(0)),
            ("machineCoreId", Value::Null),
            ("terminalId", json!("t1")),
            ("fd", json!(5)),
        ] {
            let mut invalid = meta.clone();
            invalid[key] = value;
            assert!(Upload::parse(&invalid.to_string()).is_none());
        }
    }

    #[test]
    fn staged_file_rejects_blocking_streams_and_oversized_regular_files() {
        crate::session::runtime().unwrap().block_on(async {
            let (socket, _peer) = std::os::unix::net::UnixStream::pair().unwrap();
            assert!(staged(socket.into()).await.is_err());
            let file = tempfile::tempfile().unwrap();
            file.set_len(LIMIT + 1).unwrap();
            assert!(staged(file.try_clone().unwrap().into()).await.is_err());
            file.set_len(LIMIT).unwrap();
            assert_eq!(staged(file.into()).await.unwrap().1, LIMIT);
        });
    }
}
