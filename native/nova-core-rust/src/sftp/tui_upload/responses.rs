// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0

//! russh-sftp 2.3.0 passes u32::MAX to its client read_packet even with
//! Config.max_packet_len set. Validate the SFTP length prefix before the
//! client allocates a response, with no additional buffering of file data.

use russh_sftp::client::RawSftpSession;
use std::{
    pin::Pin,
    task::{Context, Poll, ready},
};
use tokio::io::{self, AsyncRead, AsyncWrite, ReadBuf};

const MAX_PACKET: u32 = 256 * 1024;

pub(super) fn session<S: AsyncRead + AsyncWrite + Unpin + Send + 'static>(
    stream: S,
) -> RawSftpSession {
    let (reader, writer) = io::split(stream);
    RawSftpSession::new(io::join(BoundedReplies::new(reader), writer))
}

struct BoundedReplies<R> {
    reader: R,
    prefix: u32,
    prefix_bytes: u8,
    remaining: u32,
}

impl<R> BoundedReplies<R> {
    fn new(reader: R) -> Self {
        Self {
            reader,
            prefix: 0,
            prefix_bytes: 0,
            remaining: 0,
        }
    }
}

impl<R: AsyncRead + Unpin> AsyncRead for BoundedReplies<R> {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        if self.prefix_bytes == 4 {
            return Poll::Ready(Ok(())); // Malformed prefix permanently ends the stream.
        }
        let start = buf.filled().len();
        ready!(Pin::new(&mut self.reader).poll_read(cx, buf))?;
        for &byte in &buf.filled()[start..] {
            if self.remaining != 0 {
                self.remaining -= 1;
                continue;
            }
            self.prefix = (self.prefix << 8) | u32::from(byte);
            self.prefix_bytes += 1;
            if self.prefix_bytes == 4 {
                if !(5..=MAX_PACKET).contains(&self.prefix) {
                    buf.set_filled(start);
                    return Poll::Ready(Err(io::ErrorKind::UnexpectedEof.into()));
                }
                self.remaining = self.prefix;
                self.prefix = 0;
                self.prefix_bytes = 0;
            }
        }
        Poll::Ready(Ok(()))
    }
}

#[test]
fn fragmented_frames_and_invalid_lengths_are_bounded_before_allocation() {
    use tokio::io::AsyncReadExt;
    crate::session::runtime().unwrap().block_on(async {
        let frame = [0, 0, 0, 5, 2, 0, 0, 0, 3];
        for invalid in [0, 4, MAX_PACKET + 1, u32::MAX] {
            let bytes = [&frame[..], &frame[..], &invalid.to_be_bytes()].concat();
            let mut reader = BoundedReplies::new(bytes.as_slice());
            for expected in &bytes[..frame.len() * 2] {
                assert_eq!(reader.read_u8().await.unwrap(), *expected);
            }
            assert_eq!(
                reader.read_u32().await.unwrap_err().kind(),
                io::ErrorKind::UnexpectedEof
            );
            assert_eq!(reader.read(&mut [0]).await.unwrap(), 0);
        }
    });
}
