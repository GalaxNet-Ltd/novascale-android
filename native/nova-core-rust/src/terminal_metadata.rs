// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0

use std::time::{Duration, Instant};

// Mirrors nova_vt.h. Bytes are owned, never pointers into Ghostty.
#[repr(C)]
#[derive(Clone, Copy)]
pub(crate) struct Title {
    length: u16,
    bytes: [u8; 1024],
}

impl Title {
    pub const EMPTY: Self = Self {
        length: 0,
        bytes: [0; 1024],
    };

    pub fn label(&self) -> Option<String> {
        let bytes = self.bytes.get(..self.length as usize)?;
        let text = match std::str::from_utf8(bytes) {
            Ok(text) => text,
            // Ghostty caps OSC 0/2 by byte count, even inside a character.
            Err(e) if bytes.len() == self.bytes.len() && e.error_len().is_none() => {
                std::str::from_utf8(&bytes[..e.valid_up_to()]).ok()?
            }
            Err(_) => return None,
        };
        // Only expose single-line labels, without directional overrides.
        let clean: String = text
            .chars()
            .filter(|c| {
                let unsafe_format = matches!(
                    c,
                    '\u{061c}' | '\u{200e}' | '\u{200f}' | '\u{2028}'..='\u{202e}'
                        | '\u{2066}'..='\u{2069}' | '\u{feff}'
                );
                !c.is_control() && !unsafe_format
            })
            .collect();
        let clean = clean.trim();
        if clean.is_empty() {
            return None;
        }
        if clean.chars().count() <= 256 {
            return Some(clean.to_owned());
        }
        let start = clean.char_indices().nth(128)?.0;
        let end = clean.char_indices().rev().nth(126)?.0;
        Some(format!("{}…{}", &clean[..start], &clean[end..]))
    }
}

#[repr(C)]
pub(crate) struct RawMetadata {
    title: Title,
    progress: u8,
    percent: i8,
}

impl Default for RawMetadata {
    fn default() -> Self {
        Self {
            title: Title::EMPTY,
            progress: 0,
            percent: -1,
        }
    }
}

#[derive(Clone, Default, PartialEq, Eq)]
struct Metadata {
    title: Option<String>,
    progress: Progress,
}

#[derive(Clone, Copy, Default, PartialEq, Eq)]
enum Progress {
    #[default]
    None,
    Normal(Option<u8>),
    Error(Option<u8>),
    Indeterminate,
    Paused(Option<u8>),
}

impl RawMetadata {
    // OSC 9;4 is explicit terminal progress. Otherwise show the latest
    // live OSC 7501 working record, including work with no percentage.
    fn progress(&self, working: Option<i8>) -> Progress {
        let valid = |v: i8| (0..=100).contains(&v).then_some(v as u8);
        match self.progress {
            1 => Progress::Normal(valid(self.percent)),
            2 => Progress::Error(valid(self.percent)),
            3 => Progress::Indeterminate,
            4 => Progress::Paused(valid(self.percent)),
            _ => match working {
                Some(value) => match valid(value) {
                    Some(n) => Progress::Normal(Some(n)),
                    None => Progress::Indeterminate,
                },
                None => Progress::None,
            },
        }
    }
}

// One pending full state per PTY. The timer is armed only for an unsent
// change, so a final update is delivered even if SSH subsequently goes idle.
#[derive(Default)]
pub(crate) struct Updates {
    pub raw: Box<RawMetadata>,
    latest: Metadata,
    published: Metadata,
    due_after: Option<Instant>,
}

impl Updates {
    pub fn update(&mut self, metadata_changed: bool, working: Option<i8>) {
        if metadata_changed {
            self.latest.title = self.raw.title.label();
        }
        self.latest.progress = self.raw.progress(working);
    }

    pub async fn ready(&self) {
        if self.latest == self.published {
            std::future::pending::<()>().await;
        }
        if let Some(deadline) = self.due_after
            && deadline > Instant::now()
        {
            tokio::time::sleep_until(deadline.into()).await;
        }
    }

    pub fn publish(&mut self, epoch: u64) -> serde_json::Value {
        self.published.clone_from(&self.latest);
        self.due_after = Some(Instant::now() + Duration::from_millis(100));
        let (progress, percent) = match self.published.progress {
            Progress::None => ("none", None),
            Progress::Normal(n) => ("normal", n),
            Progress::Error(n) => ("error", n),
            Progress::Indeterminate => ("indeterminate", None),
            Progress::Paused(n) => ("paused", n),
        };
        serde_json::json!({
            "shellEpoch": epoch, "title": self.published.title,
            "progress": progress, "percent": percent,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn title(text: &str) -> Title {
        let mut title = Title::EMPTY;
        title.bytes[..text.len()].copy_from_slice(text.as_bytes());
        title.length = text.len() as u16;
        title
    }

    #[test]
    fn title_is_a_bounded_single_line_with_both_ends_preserved() {
        assert_eq!(
            title("\t\u{202e}💻\r\n\u{2066} build\u{2029} ")
                .label()
                .as_deref(),
            Some("💻 build")
        );
        assert_eq!(title(" \n\r\u{0000}\u{2028}").label(), None);
        let long = title(&format!("abc{}xyz", "界".repeat(320)))
            .label()
            .unwrap();
        assert_eq!(long.chars().count(), 256);
        assert!(long.starts_with("abc") && long.contains('…') && long.ends_with("xyz"));
        let mut bad = title("a");
        bad.bytes[0] = 255;
        assert_eq!(bad.label(), None);
    }

    #[test]
    fn progress_is_full_state_with_bounded_optional_percent() {
        let mut updates = Updates::default();
        updates.raw.title = title("Project");
        for (state, raw, expected, percent) in [
            (1, 0, "normal", Some(0)),
            (1, 101, "normal", None),
            (2, -1, "error", None),
            (2, 100, "error", Some(100)),
            (3, 75, "indeterminate", None),
            (4, 45, "paused", Some(45)),
            (0, 100, "none", None),
        ] {
            updates.raw.progress = state;
            updates.raw.percent = raw;
            updates.update(true, None);
            assert_eq!(
                updates.publish(17),
                json!({
                    "shellEpoch":17, "title":"Project", "progress":expected, "percent":percent,
                })
            );
        }
    }

    #[test]
    fn duplicate_or_reverted_changes_do_not_emit_and_a_quiet_tail_is_flushed() {
        tokio::runtime::Builder::new_current_thread()
            .enable_time()
            .build()
            .unwrap()
            .block_on(async {
                use tokio::time::timeout;
                let mut updates = Updates::default();
                assert!(timeout(Duration::ZERO, updates.ready()).await.is_err());
                updates.update(false, Some(0));
                timeout(Duration::ZERO, updates.ready()).await.unwrap();
                assert_eq!(updates.publish(0)["percent"], 0);
                updates.update(false, Some(1));
                updates.update(false, Some(0));
                assert!(timeout(Duration::ZERO, updates.ready()).await.is_err());
                updates.update(false, Some(2));
                updates.update(false, Some(3));
                timeout(Duration::from_secs(1), updates.ready())
                    .await
                    .unwrap();
                assert_eq!(updates.publish(0)["percent"], 3);
                updates.update(false, Some(3));
                assert!(timeout(Duration::ZERO, updates.ready()).await.is_err());
            });
    }
}
