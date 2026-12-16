// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0

//! Direct TCP framing and bounded protobuf primitives. The decoder borrows
//! length-delimited values and only walks explicitly selected nested messages.

use super::{Failure, Result};
use tokio::io::{AsyncRead, AsyncReadExt};
use zeroize::Zeroizing;

pub(super) const MAX_PACKET: usize = 16 * 1024 * 1024;
const MAX_LOGIN: usize = 256 * 1024;

#[derive(Default)]
pub(super) struct Reader {
    header: [u8; 4],
    header_read: usize,
    payload: Vec<u8>,
    read: usize,
}

impl Reader {
    // A pending command or watchdog can cancel this future at any await.
    // Keep all progress between calls. Limit the allocation as soon as the
    // header is complete, before receiving a potentially untrusted payload.
    pub async fn packet<R: AsyncRead + Unpin>(
        &mut self,
        stream: &mut R,
        authorized: bool,
    ) -> Result<Vec<u8>> {
        if self.header_read == 0 {
            self.header = [0; 4];
            take(stream, &mut self.header[..1]).await?;
            self.header_read = 1;
        }
        let width = 1 + (self.header[0] & 3) as usize;
        while self.header_read < width {
            self.header_read += take(stream, &mut self.header[self.header_read..width]).await?;
        }
        let length = (u32::from_le_bytes(self.header) >> 2) as usize;
        if length > if authorized { MAX_PACKET } else { MAX_LOGIN } {
            return Err(Failure::Protocol);
        }
        self.payload.resize(length, 0);
        while self.read < length {
            self.read += take(stream, &mut self.payload[self.read..]).await?;
        }
        self.read = 0;
        self.header_read = 0;
        Ok(std::mem::take(&mut self.payload))
    }
}

async fn take<R: AsyncRead + Unpin>(reader: &mut R, buf: &mut [u8]) -> Result<usize> {
    match reader.read(buf).await {
        Ok(0) => Err(Failure::Closed),
        Ok(n) => Ok(n),
        Err(_) => Err(Failure::Network),
    }
}

pub(super) fn frame(output: &mut Vec<u8>, payload: &[u8]) {
    let extra = match payload.len() {
        0..64 => 0,
        64..16384 => 1,
        16384..4194304 => 2,
        _ => 3,
    };
    let header = ((payload.len() as u32) << 2) | extra;
    output.extend_from_slice(&header.to_le_bytes()[..=extra as usize]);
    output.extend_from_slice(payload);
}

#[derive(Default)]
pub(super) struct Message(Zeroizing<Vec<u8>>);

impl Message {
    fn varint(&mut self, mut value: u64) {
        while value > 127 {
            self.0.push(value as u8 | 128);
            value >>= 7;
        }
        self.0.push(value as u8);
    }

    pub fn number(&mut self, tag: u32, value: u64) {
        self.varint(u64::from(tag) << 3);
        self.varint(value);
    }

    pub fn signed(&mut self, tag: u32, value: i32) {
        self.number(tag, u64::from(((value << 1) ^ (value >> 31)) as u32));
    }

    pub fn bytes(&mut self, tag: u32, value: &[u8]) {
        self.varint((u64::from(tag) << 3) | 2);
        self.varint(value.len() as u64);
        self.0.extend_from_slice(value);
    }

    pub fn message(&mut self, tag: u32, write: impl FnOnce(&mut Self)) {
        let mut inner = Self::default();
        write(&mut inner);
        self.bytes(tag, &inner.0);
    }

    pub fn payload(&self) -> &[u8] {
        &self.0
    }
}

pub(super) fn send(output: &mut Vec<u8>, tag: u32, body: impl FnOnce(&mut Message)) {
    let mut msg = Message::default();
    msg.message(tag, body);
    frame(output, msg.payload());
}

fn pull<'a>(bytes: &mut &'a [u8], len: usize) -> Result<&'a [u8]> {
    let (prefix, rest) = bytes.split_at_checked(len).ok_or(Failure::Protocol)?;
    *bytes = rest;
    Ok(prefix)
}

fn varint(bytes: &mut &[u8]) -> Result<u64> {
    let mut value = 0;
    for shift in (0..64).step_by(7) {
        let byte = pull(bytes, 1)?[0];
        if shift == 63 && byte > 1 {
            return Err(Failure::Protocol);
        }
        value |= u64::from(byte & 127) << shift;
        if byte < 128 {
            return Ok(value);
        }
    }
    Err(Failure::Protocol)
}

#[derive(Clone, Copy)]
pub(super) enum Value<'a> {
    Number(u64),
    Bytes(&'a [u8]),
    Fixed,
}

impl<'a> Value<'a> {
    pub fn bytes(self) -> Result<&'a [u8]> {
        match self {
            Self::Bytes(data) => Ok(data),
            _ => Err(Failure::Protocol),
        }
    }
}

pub(super) struct Fields<'a>(Vec<(u32, Value<'a>)>);

impl<'a> Fields<'a> {
    // Per-level and repeated-element limits bound total work. Nested messages
    // have a fixed, small depth. Unknown fields never trigger recursive parsing.
    pub fn parse(mut bytes: &'a [u8]) -> Result<Self> {
        let mut fields = Vec::new();
        while !bytes.is_empty() {
            if fields.len() == 128 {
                return Err(Failure::Protocol);
            }
            let tag = u32::try_from(varint(&mut bytes)?).map_err(|_| Failure::Protocol)?;
            if tag >> 3 == 0 {
                return Err(Failure::Protocol);
            }
            let value = match tag & 7 {
                0 => Value::Number(varint(&mut bytes)?),
                1 | 5 => {
                    pull(&mut bytes, if tag & 7 == 1 { 8 } else { 4 })?;
                    Value::Fixed
                }
                2 => {
                    let n = usize::try_from(varint(&mut bytes)?).map_err(|_| Failure::Protocol)?;
                    Value::Bytes(pull(&mut bytes, n)?)
                }
                _ => return Err(Failure::Protocol),
            };
            fields.push((tag >> 3, value));
        }
        Ok(Self(fields))
    }

    pub fn values(&self, id: u32) -> impl Iterator<Item = Value<'a>> + '_ {
        self.0
            .iter()
            .filter_map(move |&(tag, value)| (tag == id).then_some(value))
    }

    pub fn oneof(&self, tags: &[u32]) -> Result<Option<(u32, Value<'a>)>> {
        let mut found = self.0.iter().copied().filter(|(tag, _)| tags.contains(tag));
        let value = found.next();
        if found.next().is_some() {
            return Err(Failure::Protocol);
        }
        Ok(value)
    }

    pub fn number(&self, tag: u32) -> Result<u64> {
        match self.oneof(&[tag])? {
            None => Ok(0),
            Some((_, Value::Number(n))) => Ok(n),
            _ => Err(Failure::Protocol),
        }
    }

    pub fn integer(&self, tag: u32) -> Result<u32> {
        self.number(tag)?.try_into().map_err(|_| Failure::Protocol)
    }

    pub fn signed(&self, tag: u32) -> Result<i32> {
        let n = self.integer(tag)?;
        Ok((n >> 1) as i32 ^ -((n & 1) as i32))
    }

    pub fn bool(&self, tag: u32) -> Result<bool> {
        match self.number(tag)? {
            0 => Ok(false),
            1 => Ok(true),
            _ => Err(Failure::Protocol),
        }
    }

    pub fn data(&self, tag: u32) -> Result<&'a [u8]> {
        match self.oneof(&[tag])? {
            Some((_, v)) => v.bytes(),
            None => Ok(&[]),
        }
    }
}
