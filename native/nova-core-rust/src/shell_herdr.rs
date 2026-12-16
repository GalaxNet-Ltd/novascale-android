// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0

//! Read-only status for the SSH picker's Herdr client. The client renders
//! panes but consumes their OSC reports. Only fixed reasons leave this module.

use crate::session::HostKeyHandler;
use russh::{Channel, ChannelMsg, ChannelStream, client};
use serde::{Deserialize, de::DeserializeOwned};
use serde_json::{Value, json};
use std::collections::BTreeMap;
use std::sync::Arc;
use std::time::Duration;
use tokio::io::{AsyncBufRead, AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader};
use tokio::sync::mpsc;
use tokio::time::{Instant, timeout_at};

const MAX_LINE: u64 = 64 * 1024;
const MAX_PANES: usize = 128;
const DEADLINE: Duration = Duration::from_secs(5);
type Connection = client::Handle<HostKeyHandler>;
type Input = BufReader<ChannelStream<client::Msg>>;

#[derive(Default)]
pub(crate) struct Observer {
    command: Option<String>,
    creating: bool,
    receiver: Option<mpsc::Receiver<&'static str>>,
}

impl Observer {
    pub(crate) fn new(command: String, creating: bool) -> Self {
        Self {
            command: Some(format!("{command} remote-api-bridge")),
            creating,
            receiver: None,
        }
    }

    // A newly launched server has no socket until the client starts up.
    // Existing sessions can be observed immediately after the PTY exec ack.
    pub(crate) fn start(&mut self, session: &Arc<Connection>, output: bool) {
        if self.creating && !output {
            return;
        }
        let Some(command) = self.command.take() else {
            return;
        };
        let (send, receive) = mpsc::channel(8);
        self.receiver = Some(receive);
        let session = Arc::clone(session);
        tokio::spawn(async move {
            let mut api = Api {
                session: &session,
                command: &command,
                window: Instant::now(),
                requests: 0,
            };
            // Closing the shell, client detach and transport replacement all
            // drop the only receiver. No event can reach a replacement PTY.
            tokio::select! {
                biased;
                _ = send.closed() => {},
                _ = api.observe(&send) => {},
            }
        });
    }

    pub(crate) async fn next(&mut self) -> &'static str {
        if let Some(rx) = &mut self.receiver {
            if let Some(reason) = rx.recv().await {
                return reason;
            }
            self.receiver = None;
        }
        std::future::pending().await
    }
}

#[derive(Clone, Copy, Deserialize, PartialEq, Eq)]
#[serde(rename_all = "snake_case")]
enum Status {
    Idle,
    Working,
    Blocked,
    Done,
    Unknown,
}

#[derive(Deserialize)]
struct Pane {
    pane_id: String,
    workspace_id: String,
    agent_status: Status,
    #[serde(default)]
    state_change_seq: u64,
    completion_seq: Option<u64>,
}

#[derive(Deserialize)]
struct Reply {
    id: String,
    result: ResultBody,
}

#[derive(Deserialize)]
struct ResultBody {
    #[serde(rename = "type")]
    kind: String,
    panes: Option<Vec<Pane>>,
    agents: Option<Vec<Pane>>,
}

#[derive(Deserialize)]
#[serde(tag = "event")]
enum Event {
    #[serde(rename = "pane.agent_status_changed")]
    Change { data: Pane },
    #[serde(
        rename = "pane_created",
        alias = "pane_closed",
        alias = "pane.created",
        alias = "pane.closed"
    )]
    Layout,
    #[serde(other)]
    Other,
}

struct Panes(BTreeMap<String, Pane>);

impl Panes {
    fn baseline(rows: Vec<Pane>) -> Option<Self> {
        if rows.is_empty() || rows.len() > MAX_PANES {
            return None;
        }
        let mut panes = BTreeMap::new();
        for pane in rows {
            if [&pane.pane_id, &pane.workspace_id]
                .iter()
                .any(|s| s.is_empty() || s.len() > 128 || s.chars().any(char::is_control))
                || panes.insert(pane.pane_id.clone(), pane).is_some()
            {
                return None;
            }
        }
        Some(Self(panes))
    }

    fn subscriptions(&self) -> Value {
        let mut items: Vec<_> = self
            .0
            .keys()
            .map(|id| json!({"type":"pane.agent_status_changed","pane_id":id}))
            .collect();
        items.push(json!({"type":"pane.created"}));
        items.push(json!({"type":"pane.closed"}));
        json!({"subscriptions":items})
    }

    fn changed(&mut self, event: &Pane) -> Option<&mut Pane> {
        let pane = self.0.get_mut(&event.pane_id)?;
        if pane.workspace_id != event.workspace_id
            || pane.agent_status == event.agent_status
            || (pane.agent_status == Status::Done && event.agent_status == Status::Idle)
        {
            return None;
        }
        pane.agent_status = event.agent_status;
        Some(pane)
    }
}

impl Pane {
    // Herdr 0.9.5 exposes completion_seq only on the agent inventory.
    // An idle transition alone can also mean a cancelled or cleared task.
    fn confirms_completion(&mut self, agents: &[Pane]) -> bool {
        let mut matches = agents.iter().filter(|a| a.pane_id == self.pane_id);
        let Some(a) = matches.next() else {
            return false;
        };
        if matches.next().is_some()
            || a.workspace_id != self.workspace_id
            || !matches!(a.agent_status, Status::Idle | Status::Done)
            || a.state_change_seq <= self.state_change_seq
        {
            return false;
        }
        self.state_change_seq = a.state_change_seq;
        if a.completion_seq != Some(a.state_change_seq) {
            return false;
        }
        self.agent_status = Status::Done;
        true
    }
}

async fn line<T: DeserializeOwned>(input: &mut (impl AsyncBufRead + Unpin)) -> Option<T> {
    let mut bytes = Vec::new();
    input
        .take(MAX_LINE)
        .read_until(b'\n', &mut bytes)
        .await
        .ok()?;
    if bytes.last() != Some(&b'\n') {
        return None;
    }
    serde_json::from_slice(&bytes).ok()
}

struct Api<'a> {
    session: &'a Connection,
    command: &'a str,
    window: Instant,
    requests: usize,
}

// russh closes ChannelStream on drop, but a bare Channel has no such
// guard. A detach can also interrupt a request awaiting its exec reply.
struct Opening(Option<Channel<client::Msg>>);

impl Drop for Opening {
    fn drop(&mut self) {
        if let Some(channel) = self.0.take() {
            drop(channel.into_stream());
        }
    }
}

impl Api<'_> {
    // One line request per auxiliary channel. Keep the subscription open,
    // close all other channels after their reply. A host may reject additional
    // channels, in which case only this observer ends.
    async fn request(&mut self, method: &str, params: Value) -> Option<(ResultBody, Input)> {
        let now = Instant::now();
        if now.duration_since(self.window) >= Duration::from_secs(5) {
            self.window = now;
            self.requests = 0;
        }
        if self.requests >= 16 {
            return None;
        }
        self.requests += 1;
        let deadline = now + DEADLINE;
        let channel = timeout_at(deadline, self.session.channel_open_session())
            .await
            .ok()?
            .ok()?;
        let mut opening = Opening(Some(channel));
        timeout_at(deadline, async {
            let channel = opening.0.as_mut()?;
            channel.exec(true, self.command).await.ok()?;
            loop {
                match channel.wait().await? {
                    ChannelMsg::Success => return Some(()),
                    ChannelMsg::WindowAdjusted { .. } => (),
                    _ => return None,
                }
            }
        })
        .await
        .ok()??;
        let mut stream = BufReader::new(opening.0.take()?.into_stream());
        let mut request = json!({"id":method,"method":method,"params":params}).to_string();
        request.push('\n');
        let reply: Reply = timeout_at(deadline, async {
            stream.get_mut().write_all(request.as_bytes()).await.ok()?;
            line(&mut stream).await
        })
        .await
        .ok()??;
        (reply.id == method).then_some((reply.result, stream))
    }

    async fn agents(&mut self) -> Option<Vec<Pane>> {
        let (result, _) = self.request("agent.list", json!({})).await?;
        if result.kind != "agent_list" {
            return None;
        }
        result.agents.filter(|rows| rows.len() <= MAX_PANES)
    }

    async fn observe(&mut self, alerts: &mpsc::Sender<&'static str>) -> Option<()> {
        loop {
            let (list, _) = self.request("pane.list", json!({})).await?;
            if list.kind != "pane_list" {
                return None;
            }
            let mut panes = Panes::baseline(list.panes?)?;
            let (ack, mut input) = self
                .request("events.subscribe", panes.subscriptions())
                .await?;
            if ack.kind != "subscription_started" {
                return None;
            }

            // Keep reading the subscription during idle verification so its
            // SSH receive window cannot block the interactive channel.
            let (tx, mut rx) = mpsc::channel(32);
            let reader = async {
                while let Some(event) = line::<Event>(&mut input).await {
                    tx.try_send(event).ok()?;
                }
                None
            };
            let apply = async {
                loop {
                    let event = match rx.recv().await? {
                        // Herdr requires explicit pane IDs. Resubscribe on
                        // creation/removal, using a fresh silent baseline.
                        Event::Layout => return Some(()),
                        Event::Other => continue,
                        Event::Change { data } => data,
                    };
                    let Some(pane) = panes.changed(&event) else {
                        continue;
                    };
                    let reason = match pane.agent_status {
                        Status::Blocked => "attention",
                        Status::Done => "completed",
                        Status::Idle => {
                            if !self
                                .agents()
                                .await
                                .is_some_and(|a| pane.confirms_completion(&a))
                            {
                                continue;
                            }
                            "completed"
                        }
                        _ => continue,
                    };
                    let _ = alerts.try_send(reason);
                }
            };
            tokio::select! {
                result = reader => return result,
                result = apply => result?,
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn pane(status: Status, state_change_seq: u64, completion_seq: Option<u64>) -> Pane {
        Pane {
            pane_id: "w1:p1".into(),
            workspace_id: "w1".into(),
            agent_status: status,
            state_change_seq,
            completion_seq,
        }
    }

    #[test]
    fn subscription_starts_silently_and_only_tracks_listed_panes() {
        let done = || pane(Status::Done, 0, None);
        assert!(Panes::baseline(vec![done(), done()]).is_none());
        let mut panes = Panes::baseline(vec![done()]).unwrap();
        assert_eq!(
            panes.subscriptions(),
            json!({"subscriptions":[
                {"type":"pane.agent_status_changed", "pane_id":"w1:p1"},
                {"type":"pane.created"}, {"type":"pane.closed"},
            ]})
        );
        assert!(panes.changed(&done()).is_none());
        assert!(panes.changed(&pane(Status::Idle, 0, None)).is_none());
        let mut blocked = pane(Status::Blocked, 0, None);
        blocked.workspace_id = "other".into();
        assert!(panes.changed(&blocked).is_none());
        blocked.workspace_id = "w1".into();
        assert!(panes.changed(&blocked).is_some());
        assert!(panes.changed(&blocked).is_none());
        blocked.pane_id = "w1:p2".into();
        assert!(panes.changed(&blocked).is_none());
        assert!(panes.changed(&done()).is_some());
    }

    #[test]
    fn idle_needs_positive_matching_fresh_completion_evidence() {
        let mut panes = Panes::baseline(vec![pane(Status::Working, 0, None)]).unwrap();
        let target = panes.changed(&pane(Status::Idle, 0, None)).unwrap();
        let idle = |seq| pane(Status::Idle, seq, Some(seq));
        let mut unrelated = idle(2);
        unrelated.pane_id = "w1:p2".into();
        assert!(!target.confirms_completion(&[unrelated]));
        assert!(!target.confirms_completion(&[idle(2), idle(2)]));
        assert!(!target.confirms_completion(&[idle(0)]));
        assert!(!target.confirms_completion(&[pane(Status::Idle, 1, None)]));
        assert!(!target.confirms_completion(&[pane(Status::Idle, 2, Some(1))]));
        assert!(!target.confirms_completion(&[pane(Status::Working, 3, Some(3))]));
        assert!(target.confirms_completion(&[idle(4)]));
        assert!(panes.changed(&pane(Status::Done, 0, None)).is_none());
        panes.changed(&pane(Status::Working, 0, None)).unwrap();
        let target = panes.changed(&pane(Status::Idle, 0, None)).unwrap();
        assert!(!target.confirms_completion(&[idle(4)]));
        assert!(!target.confirms_completion(&[idle(2)]));
        assert!(target.confirms_completion(&[idle(7)]));
    }

    #[test]
    fn bounded_fragmented_bridge_lines_do_not_forward_remote_text() {
        tokio::runtime::Builder::new_current_thread().build().unwrap().block_on(async {
            let bytes = br#"{"id":"events.subscribe","result":{"type":"subscription_started"}}
{"data":{"agent":"private","agent_status":"working","pane_id":"w1:p1","workspace_id":"w1"},"event":"pane.agent_status_changed"}
{"data":{"title":"secret"},"event":"extra"}
{"data":{"pane":{"cwd":"secret"}},"event":"pane_created"}
{"event":"pane_closed","data":{"pane_id":"w1:p1"}}
{"event":"pane.agent_status_changed"}"#;
            let mut stream = BufReader::with_capacity(3, bytes.as_slice());
            let ack = line::<Reply>(&mut stream).await.unwrap();
            assert_eq!(ack.result.kind, "subscription_started");
            let Some(Event::Change { data }) = line(&mut stream).await else { panic!("missing event") };
            assert!(data.agent_status == Status::Working);
            assert!(matches!(line(&mut stream).await, Some(Event::Other)));
            for _ in 0..2 {
                assert!(matches!(line(&mut stream).await, Some(Event::Layout)));
            }
            assert!(line::<Event>(&mut stream).await.is_none());
            let oversized = format!("{}{{\"event\":\"extra\"}}\n"," ".repeat(MAX_LINE as usize));
            assert!(line::<Event>(&mut oversized.as_bytes()).await.is_none());
        });
    }
}
