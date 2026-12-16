// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0

//! Wire-compatible fields from rdweb's MIT session schema.
//! See third_party/rdweb for hashes and license.

use super::{
    Command, Failure, Result,
    wire::{Fields, Message, send},
};
use ring::{
    digest::{Context, SHA256},
    rand::{SecureRandom, SystemRandom},
};
use serde::{Deserialize, Serialize};

#[derive(Clone, Copy, Debug, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "lowercase")]
#[repr(u8)]
pub(super) enum Codec {
    Vp8 = 0,
    Vp9 = 1,
    H264 = 2,
    Hevc = 3,
}

#[derive(Clone, Debug, PartialEq, Eq, Serialize)]
pub(super) struct Display {
    pub x: i32,
    pub y: i32,
    pub width: u32,
    pub height: u32,
    pub name: String,
}

impl Display {
    fn parse(body: &[u8], switch: bool) -> Result<Self> {
        let m = Fields::parse(body)?;
        let base = if switch { 2 } else { 1 };
        let width = m.integer(base + 2)?;
        let height = m.integer(base + 3)?;
        let x = m.signed(base)?;
        let y = m.signed(base + 1)?;
        if !(1..=16384).contains(&width)
            || !(1..=16384).contains(&height)
            || width * height > 8192 * 8192
            || x.checked_add(width as i32 - 1).is_none()
            || y.checked_add(height as i32 - 1).is_none()
        {
            return Err(Failure::Protocol);
        }
        let name = if switch {
            String::new()
        } else {
            std::str::from_utf8(m.data(5)?)
                .map_err(|_| Failure::Protocol)?
                .chars()
                .filter(|c| {
                    !c.is_control()
                        && !matches!(c, '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}')
                })
                .take(96)
                .collect()
        };
        Ok(Self {
            x,
            y,
            width,
            height,
            name,
        })
    }

    fn point(&self, x: f32, y: f32) -> (i32, i32) {
        let offset = |v: f32, limit: u32| ((v * limit as f32) as u32).min(limit - 1) as i32;
        (
            self.x + offset(x, self.width),
            self.y + offset(y, self.height),
        )
    }
}

pub(super) struct Challenge {
    salt: Vec<u8>,
    nonce: Vec<u8>,
}

pub(super) struct Unit<'a> {
    pub data: &'a [u8],
    pub key: bool,
    pub pts: u64,
}

pub(super) enum Incoming<'a> {
    Challenge(Challenge),
    Waiting,
    Accepted(Vec<Display>, usize, &'static str),
    Heartbeat {
        time: u64,
        delay: u32,
        bitrate: u32,
    },
    Displays(Vec<Display>, usize, &'static str),
    Switch(usize, Option<Display>),
    Control(bool),
    Video {
        display: usize,
        codec: Codec,
        units: Vec<Unit<'a>>,
    },
    Ignore,
}

// Never forward arbitrary peer-supplied text into a keyboard label or log.
fn platform(raw: &[u8]) -> &'static str {
    if raw.len() > 32 {
        return "";
    }
    match std::str::from_utf8(raw)
        .unwrap_or("")
        .trim()
        .to_ascii_lowercase()
        .as_str()
    {
        "windows" => "Windows",
        "mac os" | "macos" | "mac os x" | "osx" => "macOS",
        "linux" => "Linux",
        "android" => "Android",
        "ios" => "iOS",
        _ => "",
    }
}

fn displays(body: &[u8]) -> Result<(Vec<Display>, usize, &'static str)> {
    let peer = Fields::parse(body)?;
    let mut screens = Vec::new();
    for screen in peer.values(4) {
        if screens.len() == 32 {
            return Err(Failure::Protocol);
        }
        screens.push(Display::parse(screen.bytes()?, false)?);
    }
    let index = peer.integer(5)? as usize;
    if !screens.is_empty() && index >= screens.len() {
        return Err(Failure::Protocol);
    }
    Ok((screens, index, platform(peer.data(3)?)))
}

fn video(body: &[u8]) -> Result<Incoming<'_>> {
    let video = Fields::parse(body)?;
    let (field, batch) = video
        .oneof(&[6, 7, 8, 10, 11, 12, 13])?
        .ok_or(Failure::Unsupported)?;
    let codec = match field {
        6 => Codec::Vp9,
        10 => Codec::H264,
        11 => Codec::Hevc,
        12 => Codec::Vp8,
        _ => return Err(Failure::Unsupported),
    };
    let batch = Fields::parse(batch.bytes()?)?;
    let mut units = Vec::new();
    for unit in batch.values(1) {
        if units.len() == 64 {
            return Err(Failure::Protocol);
        }
        let unit = Fields::parse(unit.bytes()?)?;
        let data = unit.data(1)?;
        if data.is_empty() {
            return Err(Failure::Protocol);
        }
        units.push(Unit {
            data,
            key: unit.bool(2)?,
            pts: unit.number(3)?,
        });
    }
    if units.is_empty() {
        return Err(Failure::Protocol);
    }
    Ok(Incoming::Video {
        display: video.integer(14)? as usize,
        codec,
        units,
    })
}

pub(super) fn receive(bytes: &[u8]) -> Result<Incoming<'_>> {
    let message = Fields::parse(bytes)?;
    let Some((field, value)) = message.oneof(&[3, 4, 5, 6, 8, 9, 19, 25])? else {
        // Clipboard, file, audio and unattended administrative features are disabled.
        return Ok(Incoming::Ignore);
    };
    let body = value.bytes()?;
    match field {
        3 | 4 => Err(Failure::Unsupported), // No relay handshake on a Direct IP stream.
        5 => {
            let heartbeat = Fields::parse(body)?;
            if heartbeat.bool(2)? {
                return Ok(Incoming::Ignore);
            }
            Ok(Incoming::Heartbeat {
                time: heartbeat.number(1)?,
                delay: heartbeat.integer(3)?,
                bitrate: heartbeat.integer(4)?,
            })
        }
        6 => video(body),
        8 => {
            let login = Fields::parse(body)?;
            match login.oneof(&[1, 2])? {
                Some((1, value)) => match value.bytes()? {
                    b"No Password Access" => Ok(Incoming::Waiting),
                    b"Wrong Password" | b"Empty Password" => Err(Failure::Password),
                    _ => Err(Failure::Denied),
                },
                Some((2, value)) => {
                    let (displays, index, platform) = displays(value.bytes()?)?;
                    if displays.is_empty() {
                        return Err(Failure::Protocol);
                    }
                    Ok(Incoming::Accepted(displays, index, platform))
                }
                _ => Err(Failure::Protocol),
            }
        }
        9 => {
            let hash = Fields::parse(body)?;
            let field = |n| {
                let bytes = hash.data(n)?;
                if !(1..=1024).contains(&bytes.len()) || std::str::from_utf8(bytes).is_err() {
                    return Err(Failure::Protocol);
                }
                Ok(bytes.to_vec())
            };
            Ok(Incoming::Challenge(Challenge {
                salt: field(1)?,
                nonce: field(2)?,
            }))
        }
        19 => {
            let misc = Fields::parse(body)?;
            match misc.oneof(&[5, 6, 9])? {
                Some((5, value)) => {
                    let data = value.bytes()?;
                    let change = Fields::parse(data)?;
                    let index = change.integer(1)? as usize;
                    // An index-only confirmation carries no new geometry.
                    // If supplied, require the same bounds as a full display.
                    let geometry = if change.integer(4)? == 0 && change.integer(5)? == 0 {
                        None
                    } else {
                        Some(Display::parse(data, true)?)
                    };
                    Ok(Incoming::Switch(index, geometry))
                }
                Some((6, value)) => {
                    let permission = Fields::parse(value.bytes()?)?;
                    if permission.integer(1)? == 0 {
                        Ok(Incoming::Control(permission.bool(2)?))
                    } else {
                        Ok(Incoming::Ignore)
                    }
                }
                Some((9, _)) => Err(Failure::Closed),
                _ => Ok(Incoming::Ignore),
            }
        }
        25 => {
            let (screens, index, platform) = displays(body)?;
            if screens.is_empty() {
                return Ok(Incoming::Ignore);
            }
            Ok(Incoming::Displays(screens, index, platform))
        }
        _ => Ok(Incoming::Ignore),
    }
}

pub(super) fn decoding(options: &mut Message, codecs: &[Codec]) {
    options.message(10, |info| {
        for (codec, tag) in [
            (Codec::Vp9, 1),
            (Codec::H264, 2),
            (Codec::Hevc, 3),
            (Codec::Vp8, 5),
        ] {
            if codecs.contains(&codec) {
                info.number(tag, 1);
            }
        }
        let preferred = if codecs.contains(&Codec::Hevc) {
            3
        } else if codecs.contains(&Codec::Vp9) {
            1
        } else if codecs.contains(&Codec::Vp8) {
            4
        } else {
            2
        };
        info.number(4, preferred);
    });
}

/// Compute the RustDesk proof from the two host-provided fields. The direct
/// transport itself provides no confidentiality or host identity.
pub(super) fn login(
    out: &mut Vec<u8>,
    peer: &str,
    codecs: &[Codec],
    challenge: Challenge,
    password: &[u8],
) -> Result<()> {
    let sha = |a: &[u8], b: &[u8]| {
        let mut digest = Context::new(&SHA256);
        digest.update(a);
        digest.update(b);
        digest.finish()
    };
    let proof = sha(sha(password, &challenge.salt).as_ref(), &challenge.nonce);
    let mut entropy = [0; 16];
    SystemRandom::new()
        .fill(&mut entropy)
        .map_err(|_| Failure::Protocol)?;
    let session = u64::from_ne_bytes(entropy[..8].try_into().unwrap()).max(1);
    // No persistent tracking ID is required for Direct IP.
    let id = 100_000_000 + u64::from_ne_bytes(entropy[8..].try_into().unwrap()) % 900_000_000;
    send(out, 7, |login| {
        login.bytes(1, peer.as_bytes());
        login.bytes(2, proof.as_ref());
        login.bytes(4, id.to_string().as_bytes());
        login.bytes(5, b"NovaScale");
        login.message(6, |options| {
            options.number(1, 3); // balanced
            options.number(7, 2); // disable audio
            options.number(8, 2); // disable clipboard
            options.number(9, 1); // disable file transfer
            decoding(options, codecs);
            options.number(11, 24);
        });
        login.number(9, 1); // acknowledge each received video packet
        login.number(10, session);
        login.bytes(11, b"1.4.3"); // compatible controller protocol
        login.bytes(13, b"Android");
    });
    Ok(())
}

pub(super) fn switch(out: &mut Vec<u8>, index: usize) {
    send(out, 19, |m| {
        m.message(5, |display| display.number(1, index as u64))
    });
    send(out, 19, |m| {
        m.message(30, |capture| capture.bytes(3, &[index as u8]))
    });
}

pub(super) fn control(name: &str) -> Option<u64> {
    Some(match name {
        "Alt" => 1,
        "Backspace" => 2,
        "CapsLock" => 3,
        "Ctrl" | "Control" => 4,
        "Delete" => 5,
        "ArrowDown" | "Down" => 6,
        "End" => 7,
        "Escape" => 8,
        "F1" => 9,
        "F10" => 10,
        "F11" => 11,
        "F12" => 12,
        "F2" => 13,
        "F3" => 14,
        "F4" => 15,
        "F5" => 16,
        "F6" => 17,
        "F7" => 18,
        "F8" => 19,
        "F9" => 20,
        "Home" => 21,
        "ArrowLeft" | "Left" => 22,
        "Meta" => 23,
        "PageDown" => 25,
        "PageUp" => 26,
        "Enter" => 27,
        "ArrowRight" | "Right" => 28,
        "Shift" => 29,
        "Space" => 30,
        "Tab" => 31,
        "ArrowUp" | "Up" => 32,
        "Insert" => 58,
        _ => return None,
    })
}

pub(super) fn input(out: &mut Vec<u8>, command: &Command, display: &Display) {
    match command {
        Command::Text { text } => send(out, 15, |event| {
            event.number(2, 1);
            event.bytes(6, text.as_bytes());
        }),
        Command::Key { key, modifiers } => {
            let code = control(key);
            if let Some(modifier @ (1 | 4 | 23 | 29)) = code {
                // A standalone modifier needs a real down/up pair on Linux.
                send(out, 15, |event| {
                    event.number(1, 1);
                    event.number(3, modifier);
                });
                send(out, 15, |event| event.number(3, modifier));
                return;
            }
            send(out, 15, |event| {
                event.number(2, 1);
                if let Some(number) = code {
                    event.number(3, number);
                } else {
                    event.number(4, u64::from(key.as_bytes()[0]));
                }
                let mut packed = Vec::new();
                for (flag, code) in [(1, 4), (2, 1), (4, 29), (8, 23)] {
                    if modifiers & flag != 0 {
                        packed.push(code);
                    }
                }
                if !packed.is_empty() {
                    event.bytes(8, &packed);
                }
            });
        }
        Command::Pointer {
            x,
            y,
            action,
            button,
            dx,
            dy,
        } => {
            let (x, y) = display.point(*x, *y);
            let mut mouse = |mask, x, y| {
                send(out, 10, |event| {
                    event.number(1, mask);
                    event.signed(2, x);
                    event.signed(3, y);
                })
            };
            // Batch aiming with the following operation. No second event can
            // move the pointer between the move and its button transitions.
            mouse(0, x, y);
            let mask = u64::from(*button) << 3;
            if matches!(action.as_str(), "click" | "down") {
                mouse(mask | 1, x, y);
            }
            if matches!(action.as_str(), "click" | "up") {
                mouse(mask | 2, x, y);
            }
            if action == "wheel" {
                mouse(3, *dx, *dy);
            }
        }
        _ => {}
    }
}
