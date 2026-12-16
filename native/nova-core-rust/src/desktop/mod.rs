// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0

//! A Direct IP desktop client. Kotlin chooses and verifies the destination,
//! then hands us its stream exactly once. No discovery, relay, file transfer,
//! audio, clipboard, executable commands or out-of-band network connections.

mod bridge;
mod client;
mod protocol;
#[cfg(test)]
mod tests;
mod wire;

use protocol::{Codec, Display};
use serde::Deserialize;
use std::{
    collections::{HashMap, VecDeque},
    os::fd::OwnedFd,
    sync::{
        Arc, Condvar, Mutex, OnceLock,
        atomic::{AtomicU64, Ordering},
    },
    time::Duration,
};
use tokio::{sync::mpsc, time::Instant};
use tokio_util::sync::CancellationToken;
use zeroize::{Zeroize, Zeroizing};

const API: u8 = 1;
const MAX_SESSIONS: usize = 2;
const MAX_FRAMES: usize = 16;
const MAX_COMMANDS: usize = 64;
const MAX_VIDEO_BYTES: usize = wire::MAX_PACKET;
const MAX_PASSWORD: usize = 4096;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
enum Failure {
    Closed,
    Network,
    Protocol,
    Unsupported,
    Timeout,
    Password,
    Denied,
}

type Result<T> = std::result::Result<T, Failure>;

impl Failure {
    fn code(self) -> &'static str {
        match self {
            Self::Closed => "closed",
            Self::Network => "network",
            Self::Protocol => "protocol",
            Self::Unsupported => "unsupported",
            Self::Timeout => "timeout",
            Self::Password => "password",
            Self::Denied => "denied",
        }
    }
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
struct Options {
    api: u8,
    peer: String,
    codecs: Vec<Codec>,
}

impl Options {
    fn valid(&self) -> bool {
        self.api == API
            && !self.peer.trim().is_empty()
            && self.peer.len() <= 1024
            && !self.peer.chars().any(char::is_control)
            && (1..=4).contains(&self.codecs.len())
            && self
                .codecs
                .iter()
                .enumerate()
                .all(|(i, codec)| !self.codecs[..i].contains(codec))
    }
}

#[derive(Deserialize)]
struct Request {
    api: u8,
    epoch: u64,
    #[serde(flatten)]
    command: Command,
}

#[derive(Deserialize)]
#[serde(tag = "type", rename_all = "lowercase", deny_unknown_fields)]
enum Command {
    Presented,
    Refresh,
    Reject {
        codec: Codec,
    },
    Select {
        index: usize,
    },
    Text {
        text: String,
    },
    Key {
        key: String,
        modifiers: u8,
    },
    Pointer {
        x: f32,
        y: f32,
        action: String,
        button: u8,
        dx: i32,
        dy: i32,
    },
}

impl Drop for Command {
    fn drop(&mut self) {
        match self {
            Self::Text { text } => text.zeroize(),
            Self::Key { key, .. } => key.zeroize(),
            _ => {}
        }
    }
}

impl Command {
    fn valid(&self) -> bool {
        match self {
            Self::Text { text } => (1..=65536).contains(&text.len()) && !text.contains('\0'),
            Self::Key { key, modifiers } => {
                *modifiers < 16
                    && (protocol::control(key).is_some()
                        || (key.len() == 1 && (key.as_bytes()[0].is_ascii_graphic() || key == " ")))
            }
            Self::Pointer {
                x,
                y,
                action,
                button,
                dx,
                dy,
            } => {
                (0.0..=1.0).contains(x)
                    && (0.0..=1.0).contains(y)
                    && matches!(action.as_str(), "move" | "down" | "up" | "click" | "wheel")
                    && matches!(button, 1 | 2 | 4)
                    && (-1200..=1200).contains(dx)
                    && (-1200..=1200).contains(dy)
            }
            _ => true,
        }
    }
}

enum Work {
    Login(Zeroizing<Vec<u8>>),
    Request(Request),
}

enum Event {
    Challenge,
    Waiting,
    Ready,
    State {
        epoch: u64,
        display: usize,
        displays: Vec<Display>,
        controllable: bool,
        platform: &'static str,
    },
    Video {
        epoch: u64,
        codec: Codec,
        key: bool,
        pts_us: u64,
        bytes: Vec<u8>,
    },
    Failure(Failure),
}

// Kotlin cannot authorize input until it has received media from the current
// generation. The network worker independently checks each command again.
#[derive(Default)]
struct Delivery {
    events: VecDeque<Event>,
    bytes: usize,
    frames: usize,
    challenge: bool,
    epoch: u64,
    display: usize,
    display_count: usize,
    delivered: bool,
    presented: bool,
    // Retained across decoder resets. Only an actual Surface presentation
    // commits a requested monitor and disarms its rollback timer.
    last_presented: Option<usize>,
    controllable: bool,
    changing: bool,
    latency: Option<(Instant, u32)>,
    failure: Option<Failure>,
}

#[derive(Default)]
struct Bus {
    current: Mutex<Delivery>,
    changed: Condvar,
}

impl Bus {
    fn publish(&self, event: Event) -> bool {
        let mut data = self.current.lock().unwrap();
        if data.failure.is_some() {
            return false;
        }
        match &event {
            Event::Challenge => data.challenge = true,
            Event::State {
                epoch,
                display,
                displays,
                controllable,
                ..
            } => {
                data.controllable = *controllable;
                data.display_count = displays.len();
                data.display = *display;
                if data.epoch != *epoch {
                    data.epoch = *epoch;
                    data.changing = false;
                    data.presented = false;
                    data.delivered = false;
                    data.frames = 0;
                    data.bytes = 0;
                    data.events
                        .retain(|e| !matches!(e, Event::State { .. } | Event::Video { .. }));
                } else if let Some(queued) = data
                    .events
                    .iter_mut()
                    .find(|e| matches!(e, Event::State { .. }))
                {
                    // Preserve the state-before-picture ordering when a duplicate
                    // monitor list arrives before the first state is consumed.
                    *queued = event;
                    return true;
                }
            }
            Event::Video { epoch, bytes, .. } => {
                if data.epoch != *epoch
                    || data.frames >= MAX_FRAMES
                    || bytes.len() > MAX_VIDEO_BYTES - data.bytes
                {
                    return false;
                }
                data.bytes += bytes.len();
                data.frames += 1;
            }
            Event::Waiting | Event::Ready => {}
            Event::Failure(_) => unreachable!(),
        }
        data.events.push_back(event);
        self.changed.notify_one();
        true
    }

    fn finish(&self, reason: Failure) {
        let mut data = self.current.lock().unwrap();
        if data.failure.is_none() {
            *data = Delivery {
                failure: Some(reason),
                ..Delivery::default()
            };
        }
        self.changed.notify_all();
    }

    fn poll(&self, delay: Duration) -> Option<Event> {
        let (mut data, _) = self
            .changed
            .wait_timeout_while(self.current.lock().unwrap(), delay, |data| {
                data.events.is_empty() && data.failure.is_none()
            })
            .unwrap();
        if let Some(reason) = data.failure {
            return Some(Event::Failure(reason));
        }
        let event = data.events.pop_front()?;
        if let Event::Video { bytes, .. } = &event {
            data.frames -= 1;
            data.bytes -= bytes.len();
            data.delivered = true;
        }
        Some(event)
    }

    fn can_input(&self, epoch: u64) -> bool {
        let d = self.current.lock().unwrap();
        d.epoch == epoch && d.presented && d.controllable && !d.changing
    }

    fn latency(&self) -> u32 {
        self.current
            .lock()
            .unwrap()
            .latency
            .filter(|(at, _)| at.elapsed() < Duration::from_secs(15))
            .map_or(0, |(_, delay)| delay)
    }
}

struct Session {
    bus: Arc<Bus>,
    commands: mpsc::Sender<Work>,
    cancel: CancellationToken,
}

impl Session {
    fn login(&self, bytes: Zeroizing<Vec<u8>>) -> bool {
        let mut data = self.bus.current.lock().unwrap();
        if !data.challenge || bytes.len() > MAX_PASSWORD {
            return false;
        }
        if self.commands.try_send(Work::Login(bytes)).is_err() {
            return false;
        }
        data.challenge = false;
        true
    }

    fn submit(&self, request: Request) -> bool {
        let mut data = self.bus.current.lock().unwrap();
        if request.api != API
            || request.epoch == 0
            || data.epoch != request.epoch
            || data.changing
            || !request.command.valid()
        {
            return false;
        }
        let resets = match request.command {
            Command::Presented => {
                data.presented = data.delivered;
                if data.presented {
                    data.last_presented = Some(data.display);
                }
                return data.presented;
            }
            Command::Select { index } => {
                if !data.presented || data.display == index || index >= data.display_count {
                    return false;
                }
                true
            }
            Command::Reject { .. } | Command::Refresh => true,
            // Absolute moves may arrive at stylus or mouse sampling rates.
            // Keep space free for button release, IME and recovery requests.
            Command::Pointer { ref action, .. }
                if action == "move" && self.commands.capacity() <= MAX_COMMANDS - 8 =>
            {
                return false;
            }
            _ if data.presented && data.controllable => false,
            _ => return false,
        };
        if self.commands.try_send(Work::Request(request)).is_err() {
            return false;
        }
        if resets {
            data.changing = true;
            data.presented = false;
        }
        true
    }

    fn close(&self) {
        self.bus.finish(Failure::Closed);
        self.cancel.cancel();
    }
}

fn sessions() -> &'static Mutex<HashMap<u64, Arc<Session>>> {
    static SESSIONS: OnceLock<Mutex<HashMap<u64, Arc<Session>>>> = OnceLock::new();
    SESSIONS.get_or_init(Default::default)
}

fn open(fd: OwnedFd, options: Options) -> Option<u64> {
    static IDS: AtomicU64 = AtomicU64::new(1);
    if !options.valid() {
        return None;
    }
    let runtime = crate::session::runtime().ok()?;
    let mut sessions = sessions().lock().unwrap();
    if sessions.len() >= MAX_SESSIONS {
        return None;
    }
    let (commands, rx) = mpsc::channel(MAX_COMMANDS);
    let bus = Arc::new(Bus::default());
    let cancel = CancellationToken::new();
    let id = IDS.fetch_add(1, Ordering::Relaxed);
    sessions.insert(
        id,
        Arc::new(Session {
            commands,
            bus: bus.clone(),
            cancel: cancel.clone(),
        }),
    );
    runtime.spawn(async move {
        let result = tokio::select! {
            biased;
            _ = cancel.cancelled() => Failure::Closed,
            result = client::run(fd, options, &bus, rx) => result.err().unwrap_or(Failure::Closed),
        };
        bus.finish(result);
    });
    Some(id)
}
