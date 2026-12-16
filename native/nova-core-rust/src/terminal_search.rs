// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0

//! Local Find. No query passes through an SSH or Herdr command or event.
pub(crate) const MAX_QUERY_BYTES: usize = 1024;

#[cfg(feature = "ghostty")]
mod vt {
    use super::MAX_QUERY_BYTES;

    const MAX_SPANS: usize = 4096;

    #[repr(C)]
    #[derive(Default)]
    struct ResultHeader {
        revision: u64,
        frame_revision: u64,
        current: u32,
        total: u32,
        count: u32,
    }

    #[repr(C)]
    #[derive(Default, Clone, Copy)]
    struct Span {
        row: u16,
        start: u16,
        end: u16,
        selected: u16,
    }

    unsafe extern "C" {
        fn nova_ghostty_search(
            handle: usize,
            query: *const u8,
            len: usize,
            direction: i32,
            result: *mut ResultHeader,
            spans: *mut Span,
            capacity: usize,
        ) -> u8;
    }

    // A newer Find presentation supersedes an older one, even across windows.
    // Delayed cleanup from an old view must not clear the new view's query.
    #[derive(Debug, Default)]
    pub(crate) struct Search {
        owner: u64,
    }

    impl Search {
        pub(crate) fn run(
            &mut self,
            handle: usize,
            owner: u64,
            query: &str,
            direction: i32,
        ) -> (u64, Vec<u8>) {
            if owner == 0
                || owner < self.owner
                || !(-1..=1).contains(&direction)
                || query.len() > MAX_QUERY_BYTES
                || query.contains('\0')
            {
                return (0, Vec::new());
            }
            if owner != self.owner {
                if query.is_empty() {
                    return (0, Vec::new());
                }
                self.clear(handle);
                self.owner = owner;
            }
            if query.is_empty() {
                self.clear(handle);
                return (0, Vec::new());
            }

            let mut header = ResultHeader::default();
            let mut spans = vec![Span::default(); MAX_SPANS];
            // SAFETY: The session mutex protects the handle. All buffers live through
            // this call. No borrowed query, result or span pointers cross JNI.
            let status = unsafe {
                nova_ghostty_search(
                    handle,
                    query.as_ptr(),
                    query.len(),
                    direction,
                    &mut header,
                    spans.as_mut_ptr(),
                    spans.len(),
                )
            };
            if status == 2 {
                return (0, vec![2]); // Yield outside the terminal lock before continuing.
            }
            if status != 1
                || header.count as usize > MAX_SPANS
                || header.current > header.total
                || header.frame_revision == 0
            {
                return (0, Vec::new());
            }
            // Version 1. The frame must match before drawing a single highlight.
            let mut packet = Vec::with_capacity(20 + header.count as usize * 8);
            packet.extend_from_slice(&1u32.to_le_bytes());
            packet.extend_from_slice(&header.frame_revision.to_le_bytes());
            packet.extend_from_slice(&header.current.to_le_bytes());
            packet.extend_from_slice(&header.total.to_le_bytes());
            for span in spans.iter().take(header.count as usize) {
                for word in [span.row, span.start, span.end, span.selected] {
                    packet.extend_from_slice(&word.to_le_bytes());
                }
            }
            (header.revision, packet)
        }

        pub(crate) fn clear(&mut self, handle: usize) {
            if self.owner != 0 {
                let mut header = ResultHeader::default();
                unsafe {
                    nova_ghostty_search(
                        handle,
                        std::ptr::null(),
                        0,
                        0,
                        &mut header,
                        std::ptr::null_mut(),
                        0,
                    );
                }
            }
        }
    }
}

#[cfg(feature = "ghostty")]
pub(crate) use vt::Search;

#[cfg(all(test, feature = "ghostty"))]
mod tests {
    use crate::terminal::TerminalState;

    fn complete(t: &mut TerminalState, owner: u64, needle: &str, direction: i32) -> (u64, Vec<u8>) {
        for _ in 0..100 {
            let result = t.find_text(owner, needle, direction);
            if result.1 != [2] {
                return result;
            }
        }
        panic!("Find did not settle");
    }

    fn int(bytes: &[u8], offset: usize) -> u32 {
        u32::from_le_bytes(bytes[offset..offset + 4].try_into().unwrap())
    }

    #[test]
    fn history_navigation_matches_exported_frame_and_ignores_retired_owner() {
        let mut terminal = TerminalState::new(32, 5, None);
        terminal.feed(b"Start milestone\r\n");
        terminal.feed(&b"log entry\r\n".repeat(100));
        terminal.feed(b"Last milestone");
        let (_, first) = complete(&mut terminal, 1, "milestone", 0);
        assert_eq!(
            (int(&first, 0), int(&first, 12), int(&first, 16)),
            (1, 1, 2)
        );
        assert_eq!(first.len(), 28);
        assert_eq!(complete(&mut terminal, 2, "milestone", 0).1, first);
        let (change, older) = complete(&mut terminal, 2, "milestone", 1);
        assert!(change > 0);
        assert_eq!(int(&older, 12), 2);
        assert_eq!(&older[4..12], &terminal.snapshot_bytes()[8..16]);
        assert_eq!(older[26], 1);
        assert!(terminal.find_text(1, "", 0).1.is_empty());
        assert!(terminal.find_text(1, "entry", 1).1.is_empty());
        assert_eq!(complete(&mut terminal, 2, "milestone", 0), (0, older));
        assert!(complete(&mut terminal, 2, "milestone", -1).0 > 0);
        assert!(terminal.drain_pty_writes().is_empty());
    }

    #[test]
    fn search_is_local_and_scoped_to_each_herdr_viewer() {
        for core in [true, false] {
            let mut t = if core {
                TerminalState::try_new_herdr_core(30, 5, None)
            } else {
                TerminalState::try_new_herdr(30, 5, None)
            }
            .unwrap();
            t.feed(b"one result\r\n");
            t.feed(&b"hello\r\n".repeat(40));
            t.feed(b"two result");
            let (_, bytes) = complete(&mut t, 3, "result", 0);
            assert_eq!(int(&bytes, 16), if core { 2 } else { 1 });
            assert_eq!(int(&complete(&mut t, 3, "missing", 0).1, 16), 0);
            assert!(t.find_text(3, "skip", 4).1.is_empty());
            assert!(t.find_text(3, &"z".repeat(1025), 0).1.is_empty());
            assert!(t.find_text(3, "", 0).1.is_empty());
            assert!(t.drain_pty_writes().is_empty());
        }
    }
}
