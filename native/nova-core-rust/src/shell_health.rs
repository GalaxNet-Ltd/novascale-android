// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0

//! A single on-demand transport round trip for an attached SSH multiplexer.
//! This lives outside the terminal command and frame queues so a burst of
//! output or a blocked PTY cannot look like a dead network.

use crate::session::{HostKeyHandler, runtime};
use russh::client;
use std::sync::{Arc, Mutex, Weak};
use std::time::Duration;
use tokio::time::timeout;
use tokio_util::sync::CancellationToken;

type Connection = client::Handle<HostKeyHandler>;
const DEADLINE: Duration = Duration::from_secs(5);

#[derive(Default)]
struct State {
    connection: Weak<Connection>,
    latest: u64,
    pending: Option<CancellationToken>,
}

#[derive(Default)]
pub(crate) struct ShellHealth {
    state: Mutex<State>,
}

/// Dropped before opening a plain shell, including on an error or cancelled task.
pub(crate) struct Attachment<'a>(&'a ShellHealth);

impl Drop for Attachment<'_> {
    fn drop(&mut self) {
        if let Ok(mut state) = self.0.state.lock() {
            state.connection = Weak::new();
            if let Some(probe) = state.pending.take() {
                probe.cancel();
            }
        }
    }
}

impl ShellHealth {
    pub(crate) fn attach(&self, session: &Arc<Connection>) -> Attachment<'_> {
        self.state.lock().expect("shell health poisoned").connection = Arc::downgrade(session);
        Attachment(self)
    }

    /// Cancellation can arrive before the IO worker starts. A late cancellation
    /// from a former presentation must never retire a newer round trip.
    pub(crate) fn cancel(&self, sequence: u64) {
        if let Ok(mut state) = self.state.lock()
            && sequence >= state.latest
        {
            state.latest = sequence;
            if let Some(probe) = state.pending.take() {
                probe.cancel();
            }
        }
    }

    /// Only invoked on an IO thread. None means the attachment is no longer
    /// eligible, or the owner cancelled it. Neither is evidence of failure.
    pub(crate) fn check(&self, sequence: u64, closed: &CancellationToken) -> Option<bool> {
        let (session, cancel) = {
            let mut state = self.state.lock().ok()?;
            if sequence <= state.latest || closed.is_cancelled() {
                return None;
            }
            let session = state.connection.upgrade()?;
            state.latest = sequence;
            let cancel = closed.child_token();
            if let Some(previous) = state.pending.replace(cancel.clone()) {
                previous.cancel();
            }
            (session, cancel)
        };
        // russh correlates both SSH_REQUEST_SUCCESS and SSH_REQUEST_FAILURE
        // for keepalive@openssh.com. Either reply proves a round trip. 0.62.2
        // also returns Ok when the reply sender drops, so check closure too.
        let healthy = runtime().ok()?.block_on(async {
            tokio::select! {
                biased;
                _ = cancel.cancelled() => false,
                result = timeout(DEADLINE, session.send_ping()) =>
                    matches!(result, Ok(Ok(()))) && !session.is_closed(),
            }
        });
        let mut state = self.state.lock().ok()?;
        if sequence != state.latest || cancel.is_cancelled() {
            return None;
        }
        state.pending = None;
        Some(healthy)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::session::{SessionEntry, SessionKind, manager};
    use serde_json::{Value, json};
    use std::net::{Ipv4Addr, TcpStream};
    use std::time::Instant;

    #[test]
    fn an_unattached_or_retired_probe_cannot_authorize_replacement() {
        let health = ShellHealth::default();
        let token = CancellationToken::new();
        assert_eq!(health.check(1, &token), None);
        health.cancel(3);
        health.cancel(1);
        assert_eq!(health.state.lock().unwrap().latest, 3);
        assert_eq!(health.check(3, &token), None);
        token.cancel();
        assert_eq!(health.check(4, &token), None);
    }

    #[test]
    #[ignore = "requires scripts/test-ssh-shell.py --host"]
    fn isolated_ssh() {
        fn next(entry: &SessionEntry, kind: &str) -> Value {
            let begin = Instant::now();
            while begin.elapsed() < Duration::from_secs(8) {
                let event = entry.poll_event(250);
                if event.is_empty() {
                    continue;
                }
                let item: Value = serde_json::from_str(&event).unwrap();
                if item["type"] == kind {
                    return item["payload"].clone();
                }
                assert!(matches!(
                    item["type"].as_str(),
                    Some("authenticated" | "connected")
                ));
            }
            panic!("missing {kind}");
        }

        let port: u16 = std::env::var("NOVA_SHELL_TEST_PORT")
            .unwrap()
            .parse()
            .unwrap();
        let request = json!({
            "host":"ssh-fixture.invalid","username":"host-probe","authentication":{"type":"none"},
            "expectedHostKey":std::env::var("NOVA_SHELL_TEST_KEY").unwrap(),
            "shellOptions":{"herdr":true,"herdrPath":"/fixture/herdr","resume":{"tool":"herdr","name":"dev"}},
        });
        let stream = TcpStream::connect((Ipv4Addr::LOCALHOST, port)).unwrap();
        let id = manager()
            .start(stream.into(), &request.to_string(), SessionKind::Shell)
            .unwrap();
        let entry = manager().get(id).unwrap();
        assert_eq!(next(&entry, "ready")["tool"], "herdr");
        // SSH request-failure and request-success each prove liveness.
        assert_eq!(entry.probe_shell(1), Some(true));
        assert_eq!(entry.probe_shell(2), Some(true));
        let pending = entry.clone();
        let worker = std::thread::spawn(move || pending.probe_shell(3));
        next(&entry, "snapshot_changed");
        let begin = Instant::now();
        entry.shell_health.cancel(3);
        assert_eq!(worker.join().unwrap(), None);
        assert!(begin.elapsed() < Duration::from_secs(1));
        assert_eq!(entry.probe_shell(3), None);
        assert_eq!(entry.probe_shell(4), Some(true));
        let begin = Instant::now();
        assert_eq!(entry.probe_shell(5), Some(false));
        assert!(begin.elapsed() >= DEADLINE);
        assert!(begin.elapsed() < DEADLINE + Duration::from_secs(2));
        manager().release(id);
        assert_eq!(entry.probe_shell(6), None);
    }
}
