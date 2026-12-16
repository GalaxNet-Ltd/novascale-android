// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0

use super::{
    Bus, Command, Event, Failure, Options, Result, Work,
    protocol::{self, Challenge, Codec, Display, Incoming, Unit},
    wire::{Reader, send},
};
use std::{os::fd::OwnedFd, time::Duration};
use tokio::{
    io::AsyncWriteExt,
    net::UnixStream,
    sync::mpsc,
    time::{Instant, sleep_until, timeout},
};
use zeroize::Zeroizing;

const LOGIN_TIME: Duration = Duration::from_secs(30);
const INITIAL_PICTURE: Duration = Duration::from_secs(30);
const IDLE_LIMIT: Duration = Duration::from_secs(60);
const KEY_LIMIT: Duration = Duration::from_secs(5);
const SWITCH_LIMIT: Duration = Duration::from_secs(6);
const WRITE_LIMIT: Duration = Duration::from_secs(10);

enum Phase {
    Hello,
    Challenged(Challenge),
    Verifying,
    Waiting,
    Viewing,
}

struct MonitorSwitch {
    previous: usize,
    deadline: Instant,
}

struct Viewer<'a> {
    bus: &'a Bus,
    options: Options,
    phase: Phase,
    deadline: Instant,
    screens: Vec<Display>,
    platform: &'static str,
    selected: usize,
    requested_monitor: Option<usize>,
    switching: Option<MonitorSwitch>,
    control: bool,
    epoch: u64,
    codec: Option<Codec>,
    withdrawn: Vec<Codec>,
    has_key: bool,
    key_deadline: Option<Instant>,
    refresh_requested: bool,
    last_pts: u64,
    last_peer_pts: Option<u64>,
}

impl<'a> Viewer<'a> {
    fn new(options: Options, bus: &'a Bus) -> Self {
        Self {
            bus,
            options,
            phase: Phase::Hello,
            deadline: Instant::now() + LOGIN_TIME,
            screens: Vec::new(),
            platform: "",
            selected: 0,
            requested_monitor: None,
            switching: None,
            // RustDesk sends revocations, and omits a positive permission on
            // normal connections. No input is possible before presentation.
            control: true,
            epoch: 0,
            codec: None,
            withdrawn: Vec::new(),
            has_key: false,
            key_deadline: None,
            refresh_requested: false,
            last_pts: 0,
            last_peer_pts: None,
        }
    }

    fn viewing(&self) -> bool {
        matches!(self.phase, Phase::Viewing)
    }

    fn publish_state(&self) {
        self.bus.publish(Event::State {
            epoch: self.epoch,
            display: self.selected,
            displays: self.screens.clone(),
            controllable: self.control,
            platform: self.platform,
        });
    }

    fn reset(&mut self) {
        self.epoch += 1;
        if self.has_key || self.epoch == 1 {
            self.deadline = Instant::now() + INITIAL_PICTURE;
        }
        self.has_key = false;
        self.last_peer_pts = None;
        self.refresh_requested = false;
        // Repeated refresh requests must not replenish a stalled codec's
        // keyframe budget while we are still waiting for its first picture.
        if self.codec.is_none() {
            self.key_deadline = None;
        }
        self.publish_state();
    }

    fn next_deadline(&self) -> Instant {
        let mut deadline = self.deadline;
        if let Some(key) = self.key_deadline {
            deadline = deadline.min(key);
        }
        if let Some(change) = &self.switching {
            deadline = deadline.min(change.deadline);
        }
        deadline
    }

    fn on_timer(&mut self, now: Instant, out: &mut Vec<u8>) -> Result<()> {
        if now >= self.deadline {
            return Err(Failure::Timeout);
        }
        if self
            .switching
            .as_ref()
            .is_some_and(|change| now >= change.deadline)
            && self.restore_monitor(out)
        {
            return Ok(());
        }
        if self.key_deadline.is_some_and(|deadline| now >= deadline) {
            self.withdraw(self.codec.ok_or(Failure::Timeout)?, out)?;
        }
        Ok(())
    }

    fn refresh(&mut self, out: &mut Vec<u8>) {
        if !self.refresh_requested {
            // A broadcast refresh restarts unrelated monitor streams too.
            // Keep the legacy request on single-display hosts.
            send(out, 19, |misc| {
                if self.screens.len() > 1 {
                    misc.number(31, self.selected as u64);
                } else {
                    misc.number(10, 1);
                }
            });
            self.refresh_requested = true;
        }
        if !self.has_key && self.codec.is_some() && self.key_deadline.is_none() {
            self.key_deadline = Some(Instant::now() + KEY_LIMIT);
        }
    }

    fn withdraw(&mut self, codec: Codec, out: &mut Vec<u8>) -> Result<()> {
        // Failure to decode a different monitor (for example an excessive
        // resolution) does not invalidate the working monitor's codec.
        if self.restore_monitor(out) {
            return Ok(());
        }
        self.options.codecs.retain(|&c| c != codec);
        if self.options.codecs.is_empty() {
            return Err(Failure::Unsupported);
        }
        if !self.withdrawn.contains(&codec) {
            self.withdrawn.push(codec);
        }
        self.codec = None;
        self.reset();
        send(out, 19, |misc| {
            misc.message(7, |options| {
                protocol::decoding(options, &self.options.codecs)
            })
        });
        self.refresh(out);
        Ok(())
    }

    fn select(&mut self, index: usize, out: &mut Vec<u8>) {
        self.selected = index;
        self.requested_monitor = Some(index);
        self.codec = None;
        self.reset();
        protocol::switch(out, index);
        self.refresh(out);
    }

    fn restore_monitor(&mut self, out: &mut Vec<u8>) -> bool {
        let Some(change) = self.switching.take() else {
            return false;
        };
        if change.previous >= self.screens.len() {
            return false;
        }
        {
            let mut data = self.bus.current.lock().unwrap();
            if data.last_presented == Some(self.selected) {
                return false;
            }
            // Serialize the decision with a late presentation callback.
            // Never re-enable an old picture, even during rollback.
            data.changing = true;
        }
        self.select(change.previous, out);
        true
    }

    fn request(&mut self, work: Work, out: &mut Vec<u8>) -> Result<()> {
        match work {
            Work::Login(password) => {
                let Phase::Challenged(challenge) =
                    std::mem::replace(&mut self.phase, Phase::Verifying)
                else {
                    return Err(Failure::Protocol);
                };
                protocol::login(
                    out,
                    &self.options.peer,
                    &self.options.codecs,
                    challenge,
                    &password,
                )?;
            }
            Work::Request(req) if self.viewing() && self.epoch == req.epoch => {
                match &req.command {
                    Command::Select { index } if *index < self.screens.len() => {
                        self.switching = Some(MonitorSwitch {
                            previous: self.selected,
                            deadline: Instant::now() + SWITCH_LIMIT,
                        });
                        self.select(*index, out)
                    }
                    Command::Refresh => {
                        self.reset();
                        self.refresh(out);
                    }
                    Command::Reject { codec } if self.codec == Some(*codec) => {
                        self.withdraw(*codec, out)?
                    }
                    Command::Reject { .. } | Command::Select { .. } => {
                        // A pending capability request raced a change of format.
                        self.reset();
                        self.refresh(out);
                    }
                    input if self.control && self.has_key && self.bus.can_input(self.epoch) => {
                        protocol::input(out, input, &self.screens[self.selected]);
                    }
                    _ => {}
                }
            }
            _ => {} // Command queued just before display, permission or codec change.
        }
        Ok(())
    }

    fn accept(&mut self, incoming: Incoming<'_>, out: &mut Vec<u8>) -> Result<()> {
        use Incoming::*;
        match incoming {
            Challenge(challenge) if matches!(self.phase, Phase::Hello) => {
                self.phase = Phase::Challenged(challenge);
                self.bus.publish(Event::Challenge);
            }
            Waiting if matches!(self.phase, Phase::Verifying) => {
                self.phase = Phase::Waiting;
                self.bus.publish(Event::Waiting);
            }
            Accepted(screens, index, platform)
                if matches!(self.phase, Phase::Verifying | Phase::Waiting) =>
            {
                self.phase = Phase::Viewing;
                self.screens = screens;
                self.selected = index;
                self.platform = platform;
                self.bus.publish(Event::Ready);
                self.reset();
            }
            Challenge(_) | Waiting | Accepted(..) => return Err(Failure::Protocol),
            Heartbeat {
                time,
                delay,
                bitrate,
            } => {
                if self.viewing() {
                    self.bus.current.lock().unwrap().latency = (1..=60_000)
                        .contains(&delay)
                        .then_some((Instant::now(), delay));
                }
                // Reconstruct only the allowed fields. Never reflect an opaque
                // packet that could contain another peer-supplied operation.
                send(out, 5, |heartbeat| {
                    heartbeat.number(1, time);
                    heartbeat.number(3, delay.into());
                    heartbeat.number(4, bitrate.into());
                });
            }
            Control(enabled) => {
                if enabled != self.control {
                    self.control = enabled;
                    if self.viewing() {
                        self.reset();
                        self.refresh(out);
                    }
                }
            }
            Video {
                display,
                codec,
                units,
            } if self.viewing() => {
                if display == self.selected {
                    self.frames(codec, units, out)?;
                }
                // Keep old or withdrawn streams flowing during renegotiation.
                send(out, 19, |misc| misc.number(12, 1));
            }
            Displays(screens, current, platform) if self.viewing() => {
                if !platform.is_empty() {
                    self.platform = platform;
                }
                let old = &self.screens[self.selected];
                let changed = screens.get(self.selected) != Some(old);
                self.screens = screens;
                if self.selected >= self.screens.len() {
                    if !self.restore_monitor(out) {
                        self.select(current, out);
                    }
                } else if changed {
                    self.reset();
                    self.refresh(out);
                } else {
                    self.publish_state();
                }
            }
            Switch(index, geometry) if self.viewing() => {
                if self.requested_monitor.is_some_and(|wanted| wanted != index) {
                    return Ok(());
                }
                let Some(screen) = self.screens.get_mut(index) else {
                    // A disconnect/reorder can retire the source while its
                    // switch reply is in transit.
                    return Ok(());
                };
                let mut geometry = geometry.unwrap_or_else(|| screen.clone());
                geometry.name.clone_from(&screen.name);
                if self.selected != index || *screen != geometry {
                    *screen = geometry;
                    self.selected = index;
                    self.codec = None;
                    self.reset();
                    self.refresh(out);
                }
            }
            Ignore => {}
            _ => return Err(Failure::Protocol),
        }
        // Traffic cannot extend authentication or key-frame deadlines.
        if self.viewing() && self.has_key {
            self.deadline = Instant::now() + IDLE_LIMIT;
        }
        Ok(())
    }

    fn frames(&mut self, codec: Codec, units: Vec<Unit<'_>>, out: &mut Vec<u8>) -> Result<()> {
        if self.withdrawn.contains(&codec) {
            return Ok(());
        }
        if !self.options.codecs.contains(&codec) {
            if self.restore_monitor(out) {
                return Ok(());
            }
            return Err(Failure::Unsupported);
        }
        if self.codec != Some(codec) {
            self.key_deadline = None;
            if self.codec.is_some() {
                self.reset();
            }
            self.codec = Some(codec);
        }
        for unit in units {
            if !self.has_key && !unit.key {
                self.refresh(out);
                continue;
            }
            // Treat peer timestamps as relative milliseconds. Rebase discontinuities,
            // negative timestamps and duplicate values to a local monotonic timeline.
            let delta = self
                .last_peer_pts
                .and_then(|old| unit.pts.checked_sub(old))
                .filter(|d| (1..=1000).contains(d))
                .map_or(1, |ms| ms * 1000);
            self.last_peer_pts = Some(unit.pts);
            self.last_pts = self.last_pts.checked_add(delta).ok_or(Failure::Protocol)?;
            let queued = self.bus.publish(Event::Video {
                epoch: self.epoch,
                codec,
                key: unit.key,
                pts_us: self.last_pts,
                bytes: unit.data.to_vec(),
            });
            if !queued {
                // Decoders depend on every inter-frame. Drop a whole generation
                // on pressure, then restart on a new key instead of feeding gaps.
                self.reset();
                self.refresh(out);
                break;
            }
            self.has_key = true;
            self.refresh_requested = false;
            self.key_deadline = None;
        }
        Ok(())
    }
}

pub(super) async fn run(
    fd: OwnedFd,
    options: Options,
    bus: &Bus,
    mut commands: mpsc::Receiver<Work>,
) -> Result<()> {
    // Both direct sockets and the Go socket-pair bridge supply connected
    // streams. This wrapper never resolves the host or opens another route.
    let socket = std::os::unix::net::UnixStream::from(fd);
    socket.set_nonblocking(true).map_err(|_| Failure::Network)?;
    let mut stream = UnixStream::from_std(socket).map_err(|_| Failure::Network)?;
    let mut reader = Reader::default();
    let mut viewer = Viewer::new(options, bus);
    loop {
        let mut out = Zeroizing::new(Vec::new());
        let deadline = viewer.next_deadline();
        tokio::select! {
            _ = sleep_until(deadline) => viewer.on_timer(Instant::now(), &mut out)?,
            work = commands.recv() => {
                viewer.request(work.ok_or(Failure::Closed)?, &mut out)?;
            }
            packet = reader.packet(&mut stream, viewer.viewing()) => {
                let packet = packet?;
                if !packet.is_empty() {
                    viewer.accept(protocol::receive(&packet)?, &mut out)?;
                }
            }
        }
        if !out.is_empty() {
            timeout(WRITE_LIMIT, stream.write_all(&out))
                .await
                .map_err(|_| Failure::Timeout)?
                .map_err(|_| Failure::Network)?;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::desktop::{API, Request, Session};

    fn monitor(x: i32) -> Display {
        Display {
            x,
            y: 0,
            width: 640,
            height: 480,
            name: String::new(),
        }
    }

    fn deliver_picture(viewer: &mut Viewer<'_>, session: &Session) {
        let frame = Unit {
            data: b"test",
            key: true,
            pts: 10,
        };
        viewer.frames(Codec::Vp8, vec![frame], &mut vec![]).unwrap();
        assert!(matches!(session.bus.poll(Duration::ZERO),
            Some(Event::State { epoch, display, platform: "Linux", .. })
                if epoch == viewer.epoch && display == viewer.selected));
        assert!(matches!(session.bus.poll(Duration::ZERO),
            Some(Event::Video { epoch, .. }) if epoch == viewer.epoch));
    }

    #[test]
    fn switch_requires_surface_presentation_and_recovers_the_previous_monitor() {
        use tokio_util::sync::CancellationToken;
        enum Reply {
            Silent,
            LatePresentation,
            Removed,
            RejectDecoder,
            Presented,
        }
        for reply in [
            Reply::Silent,
            Reply::LatePresentation,
            Reply::Removed,
            Reply::RejectDecoder,
            Reply::Presented,
        ] {
            let (commands, mut rx) = mpsc::channel(8);
            let session = Session {
                commands,
                bus: Default::default(),
                cancel: CancellationToken::new(),
            };
            let mut viewer = Viewer::new(
                Options {
                    api: API,
                    peer: "localhost".into(),
                    codecs: vec![Codec::Vp8],
                },
                &session.bus,
            );
            let issue = |epoch, command| {
                session.submit(Request {
                    api: API,
                    epoch,
                    command,
                })
            };
            let mut out = Vec::new();
            viewer.phase = Phase::Verifying;
            viewer
                .accept(
                    Incoming::Accepted(vec![monitor(0), monitor(-640)], 0, "Linux"),
                    &mut out,
                )
                .unwrap();
            assert!(matches!(
                session.bus.poll(Duration::ZERO),
                Some(Event::Ready)
            ));
            deliver_picture(&mut viewer, &session);
            assert!(issue(1, Command::Presented));
            assert!(issue(1, Command::Select { index: 1 }));
            assert!(!session.bus.can_input(1));
            viewer.request(rx.try_recv().unwrap(), &mut out).unwrap();
            let deadline = viewer.next_deadline();
            assert_eq!(deadline, viewer.switching.as_ref().unwrap().deadline);
            assert_eq!(viewer.selected, 1);
            // A geometry reply alone does not prove that any pixels arrived.
            viewer
                .accept(Incoming::Switch(1, Some(monitor(-700))), &mut out)
                .unwrap();
            assert_eq!(viewer.screens[1].x, -700);
            assert_eq!(viewer.next_deadline(), deadline);
            assert!(!issue(viewer.epoch, Command::Presented));
            let target_epoch = viewer.epoch;
            out.clear();
            match reply {
                Reply::Silent => {
                    // Retries and valid heartbeat traffic cannot keep this request pending forever.
                    assert!(issue(viewer.epoch, Command::Refresh));
                    viewer.request(rx.try_recv().unwrap(), &mut out).unwrap();
                    viewer
                        .accept(
                            Incoming::Heartbeat {
                                time: 1,
                                delay: 5,
                                bitrate: 0,
                            },
                            &mut out,
                        )
                        .unwrap();
                    assert_eq!(viewer.next_deadline(), deadline);
                    out.clear();
                    viewer.on_timer(deadline, &mut out).unwrap();
                }
                Reply::LatePresentation => {
                    deliver_picture(&mut viewer, &session);
                    viewer.on_timer(deadline, &mut out).unwrap();
                }
                Reply::Removed => {
                    viewer
                        .accept(Incoming::Displays(vec![monitor(0)], 0, ""), &mut out)
                        .unwrap();
                }
                Reply::RejectDecoder => {
                    deliver_picture(&mut viewer, &session);
                    assert!(issue(target_epoch, Command::Reject { codec: Codec::Vp8 }));
                    viewer.request(rx.try_recv().unwrap(), &mut out).unwrap();
                }
                Reply::Presented => {
                    deliver_picture(&mut viewer, &session);
                    assert!(issue(target_epoch, Command::Presented));
                    assert!(session.bus.can_input(target_epoch));
                    // A permission change immediately after presentation must
                    // not make that switch look unconfirmed again.
                    viewer.accept(Incoming::Control(false), &mut out).unwrap();
                    deliver_picture(&mut viewer, &session);
                    assert!(!session.bus.can_input(viewer.epoch));
                    out.clear();
                    viewer.on_timer(deadline, &mut out).unwrap();
                    assert!(out.is_empty());
                    assert!(viewer.switching.is_none());
                    assert_eq!(viewer.selected, 1);
                    continue;
                }
            }
            assert!(!out.is_empty());
            assert!(viewer.switching.is_none());
            assert_eq!(viewer.selected, 0);
            assert_eq!(viewer.options.codecs, vec![Codec::Vp8]);
            assert!(!issue(target_epoch, Command::Presented));
            assert!(!session.bus.can_input(viewer.epoch));
            viewer
                .accept(Incoming::Switch(1, Some(monitor(-640))), &mut out)
                .unwrap();
            assert_eq!(viewer.selected, 0);
            deliver_picture(&mut viewer, &session);
            assert!(issue(viewer.epoch, Command::Presented));
            assert!(session.bus.can_input(viewer.epoch));
        }
    }

    #[test]
    fn repeated_refreshes_and_heartbeat_cannot_extend_deadlines() {
        let bus = Bus::default();
        let mut viewer = Viewer::new(
            Options {
                api: super::super::API,
                peer: "127.0.0.1".into(),
                codecs: vec![Codec::Vp8, Codec::Vp9],
            },
            &bus,
        );
        let mut output = vec![];
        let initial = viewer.deadline;
        let ping = || Incoming::Heartbeat {
            time: 20,
            delay: 1,
            bitrate: 0,
        };
        viewer.accept(ping(), &mut output).unwrap();
        assert_eq!(viewer.on_timer(initial, &mut output), Err(Failure::Timeout));

        viewer.phase = Phase::Verifying;
        viewer
            .accept(
                Incoming::Accepted(
                    vec![Display {
                        x: 0,
                        y: 0,
                        width: 640,
                        height: 480,
                        name: String::new(),
                    }],
                    0,
                    "",
                ),
                &mut output,
            )
            .unwrap();
        let first_frame_limit = viewer.deadline;
        let delta = || Unit {
            data: b"delta",
            key: false,
            pts: 220,
        };
        viewer
            .frames(Codec::Vp9, vec![delta()], &mut output)
            .unwrap();
        let key_limit = viewer.key_deadline.unwrap();
        for _ in 0..3 {
            viewer.reset();
            viewer.refresh(&mut output);
            viewer.accept(ping(), &mut output).unwrap();
        }
        assert_eq!(viewer.deadline, first_frame_limit);
        assert_eq!(viewer.key_deadline, Some(key_limit));
        viewer.on_timer(key_limit, &mut output).unwrap();
        assert_eq!(viewer.options.codecs, vec![Codec::Vp8]);
        assert!(viewer.key_deadline.is_none());
        assert_eq!(
            viewer.on_timer(first_frame_limit, &mut output),
            Err(Failure::Timeout)
        );
        viewer
            .frames(Codec::Vp8, vec![delta()], &mut output)
            .unwrap();
        assert_eq!(
            viewer.on_timer(viewer.key_deadline.unwrap(), &mut output),
            Err(Failure::Unsupported)
        );
    }

    #[test]
    fn queue_overrun_discards_entire_generation_until_another_keyframe() {
        let bus = Bus::default();
        let mut viewer = Viewer::new(
            Options {
                api: super::super::API,
                peer: "127.0.0.1".into(),
                codecs: vec![Codec::Vp8],
            },
            &bus,
        );
        viewer.reset();
        let mut output = vec![];
        let unit = |key| Unit {
            data: b"video",
            key,
            pts: u64::MAX,
        };
        let mut batch = vec![unit(true)];
        batch.extend((0..super::super::MAX_FRAMES).map(|_| unit(false)));
        viewer.frames(Codec::Vp8, batch, &mut output).unwrap();
        assert_eq!(viewer.epoch, 2);
        assert!(viewer.refresh_requested);
        assert!(!viewer.has_key);
        assert!(matches!(
            bus.poll(Duration::ZERO),
            Some(Event::State { epoch: 2, .. })
        ));
        assert!(bus.poll(Duration::ZERO).is_none());
        viewer
            .frames(
                Codec::Vp8,
                vec![unit(false), unit(true), unit(false)],
                &mut output,
            )
            .unwrap();
        let Some(Event::Video {
            key: true,
            pts_us: first,
            ..
        }) = bus.poll(Duration::ZERO)
        else {
            panic!("need keyframe")
        };
        let Some(Event::Video {
            key: false,
            pts_us: second,
            ..
        }) = bus.poll(Duration::ZERO)
        else {
            panic!("need inter-frame")
        };
        assert!(first < second);
        assert!(bus.poll(Duration::ZERO).is_none());
    }
}
