// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0

//! Independent generation 1 framing based on the public herdr-core v0.1.22
//! protocol, https://github.com/herdrdev/herdr-core/blob/v0.1.22/schema/README.md

use super::{Result, SessionError::HerdrProtocol};
use serde_json::{Value, json};

pub(super) const DATA: u8 = 0;
pub(super) const CREDIT: u8 = 1;
pub(super) const CLOSE: u8 = 2;
pub(super) const RESIZE: u8 = 3;
pub(super) const FOCUS: u8 = 4;
pub(super) const FACTS: u8 = 5;
pub(super) const AUTOMATIC_INPUT: u8 = 6;

const HEADER: usize = 9;
// Limit the subset needed by the viewer below Core's 16 MiB protocol ceiling.
// Each stream starts with 256 KiB of credit, returned after consumption.
pub(super) const MAX_JSON: usize = 2 * 1024 * 1024;
const MAX_STREAM: usize = 256 * 1024;
const MAX_HELLO: usize = 64 * 1024;

pub(super) fn frame(out: &mut Vec<u8>, channel: u32, kind: u8, data: &[u8]) {
    out.extend_from_slice(&channel.to_le_bytes());
    out.push(kind);
    out.extend_from_slice(&(data.len() as u32).to_le_bytes());
    out.extend_from_slice(data);
}

pub(super) fn rpc(out: &mut Vec<u8>, id: u64, method: &str, params: Value) {
    let json = json!({"jsonrpc":"2.0", "id":id, "method":method, "params":params}).to_string();
    if method == "hello" {
        out.extend_from_slice(json.as_bytes());
        out.push(b'\n');
    } else {
        frame(out, 0, DATA, json.as_bytes());
    }
}

pub(super) struct Frame<'a> {
    pub channel: u32,
    pub kind: u8,
    pub body: &'a [u8],
}

#[derive(Default)]
pub(super) struct Reader {
    framed: bool,
    buffer: Vec<u8>,
    offset: usize,
}

impl Reader {
    pub fn push(&mut self, data: &[u8]) -> Result<()> {
        self.buffer.drain(..self.offset);
        self.offset = 0;
        if self.buffer.len().saturating_add(data.len()) > MAX_JSON + HEADER + MAX_STREAM {
            return Err(HerdrProtocol);
        }
        self.buffer.extend_from_slice(data);
        Ok(())
    }

    // Consume each reply before processing the next, even if the plain hello,
    // first control reply and stream frames arrive in a single SSH read.
    pub fn next(&mut self) -> Result<Option<Frame<'_>>> {
        let bytes = &self.buffer[self.offset..];
        if !self.framed {
            let end = bytes.iter().position(|b| *b == b'\n');
            if end.unwrap_or(bytes.len()) > MAX_HELLO {
                return Err(HerdrProtocol);
            }
            let Some(end) = end else { return Ok(None) };
            self.framed = true;
            self.offset += end + 1;
            return Ok(Some(Frame {
                channel: 0,
                kind: DATA,
                body: &bytes[..end],
            }));
        }
        if bytes.len() < HEADER {
            return Ok(None);
        }
        let channel = u32::from_le_bytes(bytes[..4].try_into().unwrap());
        let kind = bytes[4];
        let len = u32::from_le_bytes(bytes[5..HEADER].try_into().unwrap()) as usize;
        let limit = if channel == 0 { MAX_JSON } else { MAX_STREAM };
        if len > limit || !matches!(kind, DATA | CLOSE) || (channel == 0 && kind != DATA) {
            return Err(HerdrProtocol);
        }
        if bytes.len() < HEADER + len {
            return Ok(None);
        }
        self.offset += HEADER + len;
        Ok(Some(Frame {
            channel,
            kind,
            body: &bytes[HEADER..HEADER + len],
        }))
    }
}
