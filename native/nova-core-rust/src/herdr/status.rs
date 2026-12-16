// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0

use super::{
    ClientShellSnapshot, SemanticNotification, SemanticNotificationKind, api::schema::AgentStatus,
};
use serde_json::{Value, json};
use std::collections::HashMap;
use std::time::{Duration, Instant};

// Herdr can send an unnumbered semantic event on either side of the agent
// transition. Pair the two in the native stream before projections coalesce.
const PAIR_WINDOW: Duration = Duration::from_secs(5);

#[derive(Default)]
pub(super) struct Reports {
    serial: u64,
    recent: HashMap<String, Sent>,
}

struct Sent {
    reason: &'static str,
    at: Instant,
    confirmed: bool,
}

fn reason(status: AgentStatus) -> Option<&'static str> {
    match status {
        AgentStatus::Blocked => Some("attention"),
        AgentStatus::Done => Some("completed"),
        _ => None,
    }
}

fn valid(id: &str) -> bool {
    id.len() <= 256 && !id.trim().is_empty() && !id.chars().any(char::is_control)
}

impl Reports {
    fn emit(
        &mut self,
        boot: &str,
        pane: &str,
        reason: &'static str,
        confirmed: bool,
        out: &mut Vec<Value>,
    ) {
        if out.len() >= 8 || !valid(boot) || !valid(pane) {
            return;
        }
        if self.recent.len() >= 128
            && !self.recent.contains_key(pane)
            && let Some(oldest) = self
                .recent
                .iter()
                .min_by_key(|(_, sent)| sent.at)
                .map(|(k, _)| k.clone())
        {
            self.recent.remove(&oldest);
        }
        self.recent.insert(
            pane.into(),
            Sent {
                reason,
                at: Instant::now(),
                confirmed,
            },
        );
        // The sequence crossing JNI orders accepted events for this attachment.
        // Explicit events may have no corresponding agent sequence at all.
        self.serial += 1;
        out.push(json!({
            "bootId":boot, "paneId":pane, "reason":reason, "sequence":self.serial
        }));
    }

    pub(super) fn notification(
        &mut self,
        snapshot: &ClientShellSnapshot,
        event: &SemanticNotification,
        out: &mut Vec<Value>,
    ) {
        let kind = match event.kind {
            SemanticNotificationKind::NeedsAttention => "attention",
            SemanticNotificationKind::Finished => "completed",
            _ => return,
        };
        let Some(id) = event.pane_id.as_deref().filter(|id| valid(id)) else {
            return;
        };
        // Agents span workspaces, while the pane list can identify a visible
        // pane even if its program hasn't appeared in the agent list yet.
        let mut agents = snapshot.agents.iter().filter(|a| a.pane_id == id);
        let mut panes = snapshot.panes.iter().filter(|p| p.pane_id == id);
        let agent = agents.next();
        let pane = panes.next();
        let matches = |workspace: &str, tab: &str| {
            event.workspace_id.as_deref().is_none_or(|w| w == workspace)
                && event.tab_id.as_deref().is_none_or(|t| t == tab)
        };
        if (agent.is_none() && pane.is_none())
            || agents.next().is_some()
            || panes.next().is_some()
            || agent.is_some_and(|a| !matches(&a.workspace_id, &a.tab_id))
            || pane.is_some_and(|p| !matches(&p.workspace_id, &p.tab_id))
        {
            return;
        }
        let confirmed = agent.and_then(|a| reason(a.agent_status)) == Some(kind);
        if self.recent.get(id).is_some_and(|sent| {
            sent.reason == kind && (confirmed || sent.at.elapsed() < PAIR_WINDOW)
        }) {
            return;
        }
        self.emit(&snapshot.boot_id, id, kind, confirmed, out);
    }

    /// A first observation or replacement is a silent baseline. Compare
    /// every accepted snapshot, even on endpoints without explicit events.
    pub(super) fn changes(
        &mut self,
        old: &ClientShellSnapshot,
        new: &ClientShellSnapshot,
        out: &mut Vec<Value>,
    ) {
        let mut known = HashMap::new();
        for agent in &old.agents {
            if valid(&agent.pane_id) {
                known
                    .entry(agent.pane_id.as_str())
                    .and_modify(|v| *v = None)
                    .or_insert(Some(agent));
            }
        }
        for agent in &new.agents {
            let id = agent.pane_id.as_str();
            let Some(Some(before)) = known.remove(id) else {
                continue;
            };
            if agent.workspace_id != before.workspace_id
                || agent.tab_id != before.tab_id
                || agent.state_change_seq < before.state_change_seq
            {
                self.recent.remove(id);
                continue;
            }
            if agent.agent_status == before.agent_status
                || agent.state_change_seq == before.state_change_seq
            {
                continue;
            }
            if agent.agent_status == AgentStatus::Working {
                // Even a short new turn may legitimately complete within the pairing window.
                self.recent.remove(id);
            }
            let Some(kind) = reason(agent.agent_status) else {
                continue;
            };
            if let Some(sent) = self.recent.get_mut(id)
                && !sent.confirmed
                && sent.reason == kind
                && sent.at.elapsed() < PAIR_WINDOW
            {
                sent.confirmed = true;
                continue;
            }
            self.emit(&new.boot_id, id, kind, true, out);
        }
        for removed in known.keys() {
            self.recent.remove(*removed);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::herdr::{
        Client, ClientShellAgent, Output, SemanticNotificationKind::*, SemanticNotificationSound,
        ServerMessage, config::ToastHerdrPosition, endpoint::ENDPOINT_SNAPSHOT_KIND,
        navigation::tests::client, preflight, protocol,
    };

    fn agent(state: &str, sequence: u64) -> ClientShellAgent {
        serde_json::from_value(json!({
            "pane_id":"p", "workspace_id":"w", "tab_id":"t", "agent_status":state,
            "state_change_seq":sequence, "focused":true, "state_labels":[], "tokens":[]
        }))
        .unwrap()
    }

    fn event(kind: SemanticNotificationKind) -> SemanticNotification {
        SemanticNotification {
            kind,
            title: "private title".into(),
            body: Some("private body".into()),
            sound: Some(SemanticNotificationSound::Done),
            agent: Some("private program".into()),
            workspace_id: Some("w".into()),
            tab_id: Some("t".into()),
            pane_id: Some("p".into()),
            position: Some(ToastHerdrPosition::BottomRight),
        }
    }

    fn receive(client: &mut Client, message: ServerMessage) -> Output {
        let mut bytes = Vec::new();
        protocol::write_message(&mut bytes, &message).unwrap();
        assert!(client.receive(&bytes[..5]).unwrap().statuses.is_empty());
        client.receive(&bytes[5..]).unwrap()
    }

    fn snapshot(c: &mut Client, state: &str, sequence: u64) -> Output {
        let mut snapshot = c.snapshot.clone().unwrap();
        snapshot.revision += 1;
        snapshot.agents = vec![agent(state, sequence)];
        receive(
            c,
            ServerMessage::EndpointControl {
                kind: ENDPOINT_SNAPSHOT_KIND.into(),
                data: serde_json::to_string(&snapshot).unwrap(),
            },
        )
    }

    #[test]
    fn only_new_ordered_agent_transitions_emit_a_status() {
        let mut c = client();
        for (state, seq) in [("done", 1), ("done", 2), ("blocked", 1), ("working", 3)] {
            assert!(snapshot(&mut c, state, seq).statuses.is_empty());
        }
        let blocked = snapshot(&mut c, "blocked", 4);
        assert_eq!(blocked.ready, Some(false));
        assert_eq!(
            blocked.statuses,
            [json!({
                "bootId":"boot", "paneId":"p", "reason":"attention", "sequence":1
            })]
        );
        let done = snapshot(&mut c, "done", 5);
        assert_eq!(
            done.statuses,
            [json!({
                "bootId":"boot", "paneId":"p", "reason":"completed", "sequence":2
            })]
        );
    }

    #[test]
    fn semantic_and_snapshot_in_either_order_notify_once_per_turn() {
        let mut c = client();
        let finished = || ServerMessage::SemanticNotification(event(Finished));
        snapshot(&mut c, "working", 1);
        let explicit = receive(&mut c, finished());
        assert_eq!(
            explicit.statuses,
            [json!({
                "bootId":"boot", "paneId":"p", "reason":"completed", "sequence":1
            })]
        );
        assert!(
            explicit.state.is_empty() && explicit.ansi.is_empty() && explicit.outbound.is_empty()
        );
        assert!(receive(&mut c, finished()).statuses.is_empty());
        assert!(snapshot(&mut c, "done", 4).statuses.is_empty());
        assert!(receive(&mut c, finished()).statuses.is_empty());

        snapshot(&mut c, "working", 5);
        assert_eq!(snapshot(&mut c, "done", 6).statuses.len(), 1);
        assert!(receive(&mut c, finished()).statuses.is_empty());
        snapshot(&mut c, "working", 7);
        assert!(snapshot(&mut c, "idle", 8).statuses.is_empty());
        assert_eq!(receive(&mut c, finished()).statuses.len(), 1);
    }

    #[test]
    fn explicit_events_require_a_known_pane_but_no_agent_row_or_matching_status() {
        let notice = || ServerMessage::SemanticNotification(event(NeedsAttention));
        assert!(
            receive(&mut Client::new(1, 1), notice())
                .statuses
                .is_empty()
        );
        let mut c = client();
        assert!(receive(&mut c, notice()).statuses.is_empty());
        let snapshot = c.snapshot.as_mut().unwrap();
        snapshot.panes.push(serde_json::from_value(json!({
            "pane_id":"p","workspace_id":"w","tab_id":"t","focused":true,"right_click_passthrough":false
        })).unwrap());
        for kind in [Custom, UpdateInstalled] {
            assert!(
                receive(&mut c, ServerMessage::SemanticNotification(event(kind)))
                    .statuses
                    .is_empty()
            );
        }
        let mut other = event(Finished);
        other.tab_id = Some("another-tab".into());
        assert!(
            receive(&mut c, ServerMessage::SemanticNotification(other))
                .statuses
                .is_empty()
        );
        assert_eq!(receive(&mut c, notice()).statuses[0]["reason"], "attention");
        assert_eq!(
            receive(&mut c, ServerMessage::SemanticNotification(event(Finished))).statuses[0]["reason"],
            "completed"
        );
    }

    #[test]
    fn malformed_semantic_body_fails_preflight_before_owned_decode() {
        let payload = bincode::serde::encode_to_vec(
            ServerMessage::SemanticNotification(event(Finished)),
            bincode::config::standard(),
        )
        .unwrap();
        assert_eq!(preflight::disposition(&payload), Ok(true));
        assert!(preflight::preflight(&payload, preflight::FRAME_BUDGET).is_ok());
        for cut in 1..payload.len() {
            assert!(preflight::preflight(&payload[..cut], preflight::FRAME_BUDGET).is_err());
        }
        let mut invalid = payload[..2].to_vec();
        invalid.extend(bincode::encode_to_vec(u64::MAX, bincode::config::standard()).unwrap());
        assert!(preflight::preflight(&invalid, preflight::FRAME_BUDGET).is_err());
        let mut invalid = payload;
        *invalid.last_mut().unwrap() = 4;
        assert!(preflight::preflight(&invalid, preflight::FRAME_BUDGET).is_err());
    }
}
