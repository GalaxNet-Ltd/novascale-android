// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0

use crate::terminal::TerminalState;
use crate::terminal_metadata::{Title, Updates};
use std::collections::VecDeque;
use std::time::{Duration, Instant};

#[repr(C)]
#[derive(Clone, Copy)]
struct Report {
    state: u8,
    kind: u8,
    length: u8,
    percent: i8,
    id: [u8; 128],
}
const EMPTY: Report = Report {
    state: 0,
    kind: 0,
    length: 0,
    percent: -1,
    id: [0; 128],
};

// NovaProgramStatus. Keep the event-time title out of the live record cache.
#[repr(C)]
#[derive(Clone)]
pub(crate) struct Captured {
    report: Report,
    title: Title,
}

#[derive(Default)]
pub(crate) struct Alerts {
    pub reasons: Vec<&'static str>,
    pub titles: Vec<Option<String>>,
}

#[derive(Clone, Copy, PartialEq, Eq)]
enum Source {
    Osc,
    Herdr,
}

impl Report {
    fn key(&self) -> &[u8] {
        &self.id[..self.length as usize]
    }
}

// Records are local to a PTY, never reused across a reconnect or client detach.
pub(crate) struct Records {
    pub metadata: Updates,
    pending: Box<[Captured]>,
    known: VecDeque<Report>,
    baseline: Option<Instant>,
    next_window: Instant,
    remaining: usize,
    unpaired: VecDeque<(Instant, &'static str, Source)>,
}

impl Records {
    pub fn new(resuming: bool) -> Self {
        let now = Instant::now();
        Self {
            metadata: Updates::default(),
            pending: vec![
                Captured {
                    report: EMPTY,
                    title: Title::EMPTY
                };
                64
            ]
            .into_boxed_slice(),
            known: VecDeque::new(),
            // A multiplexer can replay an old screen while attaching.
            baseline: resuming.then_some(now + Duration::from_secs(2)),
            next_window: now + Duration::from_secs(5),
            remaining: 8,
            unpaired: VecDeque::new(),
        }
    }

    pub fn drain(&mut self, terminal: &mut TerminalState) -> Alerts {
        let count = terminal.take_programs(&mut self.pending[..]);
        let changed = terminal.take_metadata(&mut self.metadata.raw);
        let mut out = Alerts::default();
        if count == 0 && !changed {
            return out;
        }
        let now = Instant::now();
        for n in 0..count {
            if let Some(reason) = self.apply(self.pending[n].report, now)
                && self.admit(reason, Source::Osc, now)
            {
                out.reasons.push(reason);
                out.titles.push(self.pending[n].title.label());
            }
        }
        let working = self
            .known
            .iter()
            .rev()
            .find(|v| v.state == 1)
            .map(|v| v.percent);
        self.metadata.update(changed, working);
        out
    }

    pub fn admit_herdr(&mut self, reason: &'static str) -> bool {
        self.admit(reason, Source::Herdr, Instant::now())
    }

    // A relay may also pass through the inner OSC. Its record ID does not
    // identify a pane. Pair matching outcomes once, in either order, without
    // merging distinct panes or distinct OSC records from the same source.
    fn admit(&mut self, reason: &'static str, source: Source, now: Instant) -> bool {
        let kind = match reason {
            "permission" | "question" | "auth" => "attention",
            other => other,
        };
        self.unpaired
            .retain(|(at, _, _)| now.duration_since(*at) < Duration::from_secs(2));
        if let Some(index) = self
            .unpaired
            .iter()
            .position(|(_, old, from)| *old == kind && *from != source)
        {
            self.unpaired.remove(index);
            return false;
        }
        if now >= self.next_window {
            self.remaining = 8;
            self.next_window = now + Duration::from_secs(5);
        }
        if self.remaining == 0 {
            return false;
        }
        self.remaining -= 1;
        if self.baseline.is_some() {
            self.unpaired.push_back((now, kind, source));
        }
        true
    }

    fn apply(&mut self, report: Report, now: Instant) -> Option<&'static str> {
        if report.length > 128 {
            return None;
        }
        let id = report.key();
        match report.state {
            0..=4 => (),
            5 => {
                self.known.retain(|v| {
                    !id.is_empty()
                        && v.key() != id
                        && !v
                            .key()
                            .strip_prefix(id)
                            .is_some_and(|suffix| suffix.starts_with(b"/"))
                });
                return None;
            }
            6 => {
                self.known.retain(|v| matches!(v.state, 2 | 4));
                return None;
            }
            _ => return None,
        }
        let prior = self
            .known
            .iter()
            .position(|v| v.key() == id)
            .and_then(|i| self.known.remove(i));
        if self.known.len() == 128 {
            self.known.pop_front();
        }
        self.known.push_back(report);
        if prior.is_some_and(|v| v.state == report.state)
            || (prior.is_none() && self.baseline.is_some_and(|until| now < until))
        {
            return None;
        }
        match report.state {
            2 => Some("completed"),
            3 => Some(match report.kind {
                1 => "permission",
                2 => "question",
                3 => "auth",
                _ => "attention",
            }),
            4 => Some("failed"),
            _ => None,
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn report(id: &str, state: u8) -> Report {
        let mut value = Report {
            state,
            length: id.len() as u8,
            ..EMPTY
        };
        value.id[..id.len()].copy_from_slice(id.as_bytes());
        value
    }

    #[test]
    fn notify_once_per_transition_and_clear_subtrees() {
        let now = Instant::now();
        let mut records = Records::new(false);
        for id in ["build", "build/web", "builder"] {
            assert_eq!(records.apply(report(id, 3), now), Some("attention"));
            assert_eq!(records.apply(report(id, 3), now), None);
        }
        records.apply(report("build", 5), now);
        assert_eq!(records.known.len(), 1);
        assert_eq!(records.apply(report("builder", 3), now), None);
        records.apply(report("", 6), now);
        assert_eq!(records.apply(report("builder", 3), now), Some("attention"));
        assert_eq!(records.apply(report("builder", 2), now), Some("completed"));
        assert_eq!(records.apply(report("builder", 4), now), Some("failed"));
        records.apply(report("", 5), now);
        assert!(records.known.is_empty());
    }

    #[test]
    fn replay_and_flood_stay_bounded() {
        let mut records = Records::new(true);
        let now = Instant::now();
        for id in 0..1000 {
            assert_eq!(records.apply(report(&format!("job{id}"), 2), now), None);
        }
        assert_eq!(records.known.len(), 128);
        records.apply(report("job999", 1), now);
        assert_eq!(records.apply(report("job999", 2), now), Some("completed"));
        assert_eq!(
            records.apply(report("fresh", 3), now + Duration::from_secs(3)),
            Some("attention")
        );
    }

    #[test]
    fn overlapping_osc_and_bridge_reports_pair_once_and_share_the_budget() {
        let mut records = Records::new(true);
        let now = Instant::now();
        assert!(records.admit("permission", Source::Osc, now));
        assert!(!records.admit("attention", Source::Herdr, now));
        assert!(records.admit("attention", Source::Herdr, now));
        assert!(records.admit("completed", Source::Herdr, now));
        assert!(!records.admit("completed", Source::Osc, now));
        assert!(records.admit("completed", Source::Osc, now));
        assert!(records.admit("completed", Source::Herdr, now + Duration::from_secs(3)));
        for _ in 0..3 {
            assert!(records.admit("completed", Source::Herdr, now + Duration::from_secs(3)));
        }
        assert!(!records.admit("failed", Source::Osc, now + Duration::from_secs(3)));
        assert!(records.admit("failed", Source::Osc, now + Duration::from_secs(5)));
    }

    #[cfg(feature = "ghostty")]
    #[test]
    fn ghostty_captures_alert_titles_at_the_event_and_progress_at_the_end_of_the_write() {
        let mut terminal = TerminalState::new(80, 24, None);
        let mut records = Records::new(false);
        terminal.watch_programs();
        terminal
            .feed(b"\x1b]2;Compiler\x07\x1b]7501;state=working:id=x:progress=21\x07\x1b]7501;sta");
        assert!(records.drain(&mut terminal).reasons.is_empty());
        assert_eq!(
            records.metadata.publish(0),
            serde_json::json!({
                "shellEpoch": 0, "title": "Compiler", "progress": "normal", "percent": 21,
            })
        );
        terminal.feed(
            b"te=done:id=x\x07\x1b]0;Prompt\x07\
            \x1b]7501;state=done:id=x\x07\
            \x1b]7501;state=blocked:id=y:title=UGxhbg==:msg=U2VjcmV0\x07\
            \x1b]2;\x07\x1b]7501;state=error:id=z\x07",
        );
        let alerts = records.drain(&mut terminal);
        assert_eq!(alerts.reasons, ["completed", "attention", "failed"]);
        assert_eq!(
            alerts.titles,
            [Some("Compiler".to_string()), Some("Plan".to_string()), None]
        );
        assert_eq!(
            records.metadata.publish(0),
            serde_json::json!({
                "shellEpoch": 0, "title": null, "progress": "none", "percent": null,
            })
        );
    }

    #[cfg(feature = "ghostty")]
    #[test]
    fn ghostty_byte_limit_does_not_discard_a_multibyte_title() {
        let mut terminal = TerminalState::new(80, 24, None);
        let mut records = Records::new(false);
        terminal.watch_programs();
        terminal.feed(format!("\x1b]2;prefix{}\x07", "界".repeat(450)).as_bytes());
        assert!(records.drain(&mut terminal).reasons.is_empty());
        let state = records.metadata.publish(0);
        let label = state["title"].as_str().unwrap();
        assert_eq!(label.chars().count(), 256);
        assert!(label.starts_with("prefix") && label.ends_with('界'));
    }

    #[cfg(feature = "ghostty")]
    #[test]
    fn ghostty_working_progress_falls_back_per_record_and_clears_on_prompt() {
        let mut terminal = TerminalState::new(80, 24, None);
        let mut records = Records::new(false);
        terminal.watch_programs();
        for (bytes, progress, percent) in [
            (
                "\x1b]7501;state=working:id=a:progress=33\x07",
                "normal",
                Some(33),
            ),
            ("\x1b]7501;state=working:id=b\x07", "indeterminate", None),
            ("\x1b]9;4;4;71\x07", "paused", Some(71)),
            ("\x1b]7501;state=clear:id=b\x07", "paused", Some(71)),
            ("\x1b]9;4;0;\x07", "normal", Some(33)),
            ("\x1b]133;A\x07", "none", None),
        ] {
            terminal.feed(bytes.as_bytes());
            assert!(records.drain(&mut terminal).reasons.is_empty());
            assert_eq!(
                records.metadata.publish(1),
                serde_json::json!({
                    "shellEpoch": 1, "title": null, "progress": progress, "percent": percent,
                })
            );
        }
    }
}
