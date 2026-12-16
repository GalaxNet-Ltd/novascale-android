// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0

use super::inventory::{Inventory, Record, Snapshot};
use super::layout::{Layout, Machines};
use super::target::{Attach, Creation, alias, local_id, valid_core};
use super::wire::{self, Frame, frame, rpc};
use super::{
    Result,
    SessionError::{HerdrCompatibility, HerdrProtocol, HerdrProtocolDetail},
};
use crate::herdr_transport::decode_input;
use crate::model::{Command, CoreEvent, StartRequest, TerminalThemeConfig};
use crate::session::{EventSender, emit};
use crate::terminal::TerminalState;
use serde::Deserialize;
use serde_json::{Value, json};
use std::collections::{HashMap, HashSet};
use std::sync::{
    Arc, Mutex,
    atomic::{AtomicU64, Ordering},
};
use std::time::Duration;
use tokio::time::Instant;

const SETUP: Duration = Duration::from_secs(15);
const HEARTBEAT_LIMIT: Duration = Duration::from_secs(45);
const UNAVAILABLE: super::SessionError =
    HerdrProtocolDetail("Herdr Core terminal is no longer available");

#[derive(Deserialize)]
pub(super) struct Reply {
    pub jsonrpc: String,
    pub id: u64,
    pub result: Option<Body>,
    pub error: Option<serde::de::IgnoredAny>,
}

#[derive(Deserialize)]
pub(super) struct Core {
    pub id: String,
}

#[derive(Deserialize)]
pub(super) struct Body {
    pub generation: Option<u32>,
    pub framed: Option<bool>,
    pub core: Option<Core>,
    pub methods: Option<Vec<String>>,
    pub machines: Option<Machines>,
    pub path: Option<String>,
    pub bytes: Option<u64>,
    features: Option<Vec<String>>,
    channel: Option<u32>,
    seq: Option<u64>,
    terminals: Option<Snapshot>,
    terminal: Option<Record>,
    address: Option<String>,
    state: Option<String>,
    automatic_input: Option<bool>,
    value: Option<Value>,
}

#[derive(Debug, PartialEq, Eq)]
enum Stage {
    Hello,
    Subscribe,
    Registry,
    Browse,
    CheckOwner,
    CheckSpace,
    Run,
    AwaitCreated,
    Attach,
    Paint,
    Ready,
}

enum Pending {
    Hello,
    Subscribe,
    Machines {
        dirty: bool,
    },
    Document {
        machine: String,
        owner: Option<String>,
        dirty: bool,
    },
    Run,
    Attach,
    Probe(String),
}

pub(super) struct Client {
    terminal: Arc<Mutex<TerminalState>>,
    epoch: Arc<AtomicU64>,
    events: EventSender,
    stage: Stage,
    deadline: Instant,
    owner_deadline: Option<Instant>,
    pending: HashMap<u64, Pending>,
    next_id: u64,
    probe_id: u64,
    inventory: Inventory,
    layout: Layout,
    core_id: String,
    can_create: bool,
    can_upload: bool,
    has_registry: bool,
    has_layouts: bool,
    supports_automatic: bool,
    automatic: bool,
    preexisting: HashSet<String>,
    creation: Option<(Creation, String)>,
    target: Attach,
    generation: u64,
    viewer: u32,
    closing: HashSet<u32>,
    columns: u16,
    rows: u16,
    cell: Option<[u32; 2]>,
    theme: Option<TerminalThemeConfig>,
    focused: bool,
}

impl Client {
    pub fn new(
        request: &StartRequest,
        terminal: Arc<Mutex<TerminalState>>,
        epoch: Arc<AtomicU64>,
        events: EventSender,
    ) -> Self {
        Self {
            terminal,
            epoch,
            events,
            stage: Stage::Hello,
            deadline: Instant::now() + SETUP,
            owner_deadline: None,
            pending: HashMap::from([(1, Pending::Hello)]),
            next_id: 2,
            probe_id: 0,
            inventory: Inventory::default(),
            layout: Layout::default(),
            core_id: String::new(),
            can_create: false,
            can_upload: false,
            has_registry: false,
            has_layouts: false,
            supports_automatic: false,
            automatic: false,
            preexisting: HashSet::new(),
            creation: None,
            target: Attach::default(),
            generation: 0,
            viewer: 0,
            closing: HashSet::new(),
            columns: request.columns as u16,
            rows: request.rows as u16,
            cell: None,
            theme: request.terminal_theme.clone(),
            focused: request.herdr_focused,
        }
    }

    pub fn hello() -> Vec<u8> {
        let mut out = Vec::new();
        rpc(
            &mut out,
            1,
            "hello",
            json!({"generation":1,"framed":true,"features":["automatic_input"]}),
        );
        out
    }

    pub fn deadline(&self) -> Instant {
        self.owner_deadline
            .map_or(self.deadline, |v| v.min(self.deadline))
    }

    pub fn publish(&self, kind: &str, payload: Value) {
        let mut event = CoreEvent::named(kind);
        event.payload = Some(&payload);
        emit(&self.events, event);
    }

    fn publish_rows(&self) {
        if matches!(
            self.stage,
            Stage::Hello | Stage::Subscribe | Stage::Registry
        ) || (self.target.machine_core_id.is_some() && self.checking_registry())
        {
            return;
        }
        let mut payload = json!({
            "coreId":self.core_id,"canCreate":self.can_create,"canUpload":self.can_upload,
            "machines":self.layout.machines(),"spaces":self.layout.spaces(),
            "terminals":self.inventory.rows(&self.layout,false)
        });
        // Leave space for status notifications, receipts and protocol errors.
        // Metadata can grow across many updates after a small initial snapshot.
        if payload.to_string().len() > 1536 * 1024 {
            payload["spaces"] = json!([]);
            payload["terminals"] = Value::Array(self.inventory.rows(&self.layout, true));
        }
        self.publish("herdr_core_inventory", payload);
    }

    fn request(
        &mut self,
        out: &mut Vec<u8>,
        operation: Pending,
        method: &str,
        params: Value,
    ) -> Result<u64> {
        if self.pending.len() >= 96 {
            return Err(HerdrProtocol);
        }
        let id = self.next_id;
        self.next_id = id.checked_add(1).ok_or(HerdrProtocol)?;
        self.pending.insert(id, operation);
        rpc(out, id, method, params);
        Ok(id)
    }

    fn checking_registry(&self) -> bool {
        self.pending
            .values()
            .any(|v| matches!(v, Pending::Machines { .. }))
    }

    fn machines(&mut self, out: &mut Vec<u8>) -> Result<()> {
        if !self.has_registry {
            return Ok(());
        }
        if self.target.machine_core_id.is_some() {
            self.owner_deadline
                .get_or_insert_with(|| Instant::now() + SETUP);
        }
        for item in self.pending.values_mut() {
            if let Pending::Machines { dirty } = item {
                *dirty = true;
                return Ok(());
            }
        }
        self.request(
            out,
            Pending::Machines { dirty: false },
            "machine.list",
            json!({}),
        )?;
        Ok(())
    }

    fn document(&mut self, machine: String, out: &mut Vec<u8>) -> Result<()> {
        if !self.has_layouts {
            return Ok(());
        }
        for item in self.pending.values_mut() {
            if let Pending::Document {
                machine: name,
                dirty,
                ..
            } = item
                && *name == machine
            {
                *dirty = true;
                return Ok(());
            }
        }
        let owner = self.layout.connected(&machine).map(str::to_owned);
        let mut params = json!({"name":"herdr-app"});
        if !machine.is_empty() {
            let Some(id) = &owner else { return Ok(()) };
            params["on"] = json!(id);
        }
        self.request(
            out,
            Pending::Document {
                machine,
                owner,
                dirty: false,
            },
            "doc.get",
            params,
        )?;
        Ok(())
    }

    fn registry_reply(&mut self, machines: Option<Machines>, out: &mut Vec<u8>) -> Result<()> {
        self.owner_deadline = None;
        self.layout.apply_machines(&self.core_id, machines);
        self.inventory.bind_registry(&self.layout);
        if self.target.machine_core_id.is_some()
            && (!self.layout.owns(&self.target)
                || !self.inventory.contains(&self.target.terminal_id))
        {
            return Err(UNAVAILABLE);
        }
        if self.stage == Stage::Registry {
            self.stage = Stage::Browse;
            self.deadline = Instant::now() + HEARTBEAT_LIMIT;
        }
        self.publish_rows();
        if self.stage == Stage::CheckOwner {
            self.attach(out)?;
        }
        let names: Vec<_> = self
            .layout
            .machines()
            .iter()
            .filter(|m| m.state == "connected")
            .map(|m| m.name.clone())
            .collect();
        for name in names {
            self.document(name, out)?;
        }
        Ok(())
    }

    fn control(&mut self, body: &[u8], out: &mut Vec<u8>) -> Result<()> {
        let reply: Reply = serde_json::from_slice(body).map_err(|_| HerdrProtocol)?;
        if reply.jsonrpc != "2.0" || reply.result.is_some() == reply.error.is_some() {
            return Err(HerdrProtocol);
        }
        let pending = self.pending.remove(&reply.id).ok_or(HerdrProtocol)?;
        match pending {
            Pending::Machines { dirty } => {
                if dirty {
                    return self.machines(out);
                }
                self.registry_reply(reply.result.and_then(|v| v.machines), out)?;
            }
            Pending::Document {
                machine,
                owner,
                dirty,
            } => {
                if dirty {
                    return self.document(machine, out);
                }
                if !machine.is_empty() && self.layout.connected(&machine) != owner.as_deref() {
                    return Ok(());
                }
                let local = machine.is_empty();
                self.layout
                    .update(machine, reply.result.and_then(|v| v.value), &self.inventory);
                self.publish_rows();
                if local && self.stage == Stage::CheckSpace {
                    let (request, expected) = self.creation.take().ok_or(HerdrProtocol)?;
                    if self
                        .layout
                        .local_folder(request.space_id.as_deref().ok_or(HerdrProtocol)?)
                        != Some(expected.as_str())
                    {
                        return Err(UNAVAILABLE);
                    }
                    self.create(request, out)?;
                }
            }
            Pending::Hello if self.stage == Stage::Hello => {
                let r = reply.result.ok_or(HerdrCompatibility)?;
                let methods = r.methods.ok_or(HerdrCompatibility)?;
                let supports = |method: &str| methods.iter().any(|m| m == method);
                let core = r.core.ok_or(HerdrCompatibility)?;
                if r.generation != Some(1)
                    || r.framed != Some(true)
                    || !valid_core(&core.id)
                    || !["terminal.attach", "events.subscribe", "server.status"]
                        .into_iter()
                        .all(supports)
                {
                    return Err(HerdrCompatibility);
                }
                self.core_id = core.id;
                self.can_create = supports("terminal.run");
                self.can_upload = supports("terminal.put");
                self.has_registry = supports("machine.list");
                self.has_layouts = supports("doc.get");
                self.supports_automatic = r
                    .features
                    .is_some_and(|v| v.iter().any(|f| f == "automatic_input"));
                self.stage = Stage::Subscribe;
                self.request(out, Pending::Subscribe, "events.subscribe", json!({}))?;
            }
            Pending::Subscribe if self.stage == Stage::Subscribe => {
                let r = reply.result.ok_or(HerdrProtocol)?;
                self.inventory.channel = r.channel.filter(|c| *c != 0).ok_or(HerdrProtocol)?;
                self.inventory.reset(
                    r.seq.ok_or(HerdrProtocol)?,
                    r.terminals.ok_or(HerdrProtocol)?,
                )?;
                if self.has_registry {
                    self.stage = Stage::Registry;
                    self.machines(out)?;
                } else {
                    self.stage = Stage::Browse;
                    self.deadline = Instant::now() + HEARTBEAT_LIMIT;
                    self.publish_rows();
                }
                self.document(String::new(), out)?;
            }
            Pending::Run if self.stage == Stage::Run => {
                let r = reply.result.ok_or(HerdrProtocol)?;
                let id = r.address.filter(|s| local_id(s)).ok_or(HerdrProtocol)?;
                if self.preexisting.contains(&id) || r.state.as_deref() != Some("live") {
                    return Err(HerdrProtocol);
                }
                self.preexisting.clear();
                self.target = Attach {
                    core_id: self.core_id.clone(),
                    terminal_id: id,
                    ..Default::default()
                };
                // The ordered created event can arrive on either side of this
                // reply. Never resend a mutating request to resolve uncertainty.
                if self.inventory.contains(&self.target.terminal_id) {
                    self.attach(out)?;
                } else {
                    self.stage = Stage::AwaitCreated;
                }
            }
            Pending::Attach if self.stage == Stage::Attach => {
                let r = reply.result.ok_or(UNAVAILABLE)?;
                let record = r.terminal.ok_or(HerdrProtocol)?;
                if !record.live()
                    || record.address != self.target.terminal_id
                    || !self.inventory.contains(&record.address)
                    || !self.layout.owns(&self.target)
                    || (self.target.machine_core_id.is_some() && self.checking_registry())
                {
                    return Err(UNAVAILABLE);
                }
                self.viewer = r
                    .channel
                    .filter(|id| {
                        *id != 0 && *id != self.inventory.channel && !self.closing.contains(id)
                    })
                    .ok_or(HerdrProtocol)?;
                self.automatic = self.supports_automatic && r.automatic_input == Some(true);
                self.stage = Stage::Paint;
                self.geometry(out);
            }
            Pending::Probe(nonce) => {
                if reply.result.and_then(|v| v.core).ok_or(HerdrProtocol)?.id != self.core_id {
                    return Err(HerdrProtocol);
                }
                if self.probe_id == reply.id {
                    self.publish("herdr_health", json!({"nonce":nonce,"healthy":true}));
                }
            }
            _ => return Err(HerdrProtocol),
        }
        Ok(())
    }

    fn begin(&mut self, core_id: &str, epoch: u64, out: &mut Vec<u8>) -> Result<()> {
        if self.core_id != core_id || self.generation != epoch {
            return Err(UNAVAILABLE);
        }
        self.deadline = Instant::now() + SETUP;
        self.generation = self.generation.checked_add(1).ok_or(HerdrProtocol)?;
        if self.viewer != 0 {
            if self.closing.len() >= 4 {
                return Err(HerdrProtocol);
            }
            self.closing.insert(self.viewer);
            frame(out, self.viewer, wire::CLOSE, &[]);
            self.viewer = 0;
            // Dispose the old parser, history, keyboard modes, graphics, OSC
            // state and pending replies. Do not replay a synthetic reset.
            let mut terminal = self.terminal.lock().expect("terminal state poisoned");
            self.epoch.store(0, Ordering::Release);
            *terminal = TerminalState::try_new_herdr_core(
                self.columns.into(),
                self.rows.into(),
                self.theme.as_ref(),
            )
            .ok_or(HerdrProtocol)?;
            if let Some([w, h]) = self.cell {
                terminal.resize_with_metrics(self.columns.into(), self.rows.into(), w, h);
                let _ = terminal.drain_pty_writes();
            }
        }
        self.target = Attach::default();
        self.owner_deadline = None;
        Ok(())
    }

    fn attach(&mut self, out: &mut Vec<u8>) -> Result<()> {
        if !self.inventory.contains(&self.target.terminal_id) || !self.layout.owns(&self.target) {
            return Err(UNAVAILABLE);
        }
        let address = self.target.wire_address().ok_or(HerdrProtocol)?;
        self.stage = Stage::Attach;
        self.request(out,Pending::Attach,"terminal.attach",json!({
            "terminal":address,"cols":self.columns,"rows":self.rows,"display":self.display(),"history":200
        }))?;
        Ok(())
    }

    fn create(&mut self, request: Creation, out: &mut Vec<u8>) -> Result<()> {
        let mut params = json!({});
        if let Some(name) = request.name {
            params["name"] = json!(name);
        }
        if let Some(folder) = request.cwd {
            params["cwd"] = json!(folder);
        }
        if let Some(id) = request.space_id {
            let folder = self.layout.local_folder(&id).ok_or(UNAVAILABLE)?;
            if !folder.is_empty() && params.get("cwd").is_none() {
                params["cwd"] = json!(folder);
            }
            params["labels"] = json!({"herdr.space":id});
        }
        self.preexisting = self.inventory.ids();
        self.stage = Stage::Run;
        self.request(out, Pending::Run, "terminal.run", params)?;
        Ok(())
    }

    pub fn accepts_upload(&self, metadata: &super::Upload) -> bool {
        self.can_upload
            && self.stage == Stage::Ready
            && metadata.epoch == self.generation
            && metadata.target.core_id == self.core_id
            && metadata.target.terminal_id == self.target.terminal_id
            && metadata.target.machine_core_id == self.target.machine_core_id
            && self.inventory.contains(&self.target.terminal_id)
            && self.layout.owns(&self.target)
            && (self.target.machine_core_id.is_none() || !self.checking_registry())
    }
    fn display(&self) -> Value {
        let mut display = json!({});
        if let Some(theme) = &self.theme {
            display["fg"] = json!(format!("#{:06x}", theme.foreground));
            display["bg"] = json!(format!("#{:06x}", theme.background));
            display["cursor"] = json!(format!("#{:06x}", theme.cursor));
        }
        if let Some(cell) = self.cell {
            display["cell"] = json!(cell);
        }
        display
    }

    fn geometry(&self, out: &mut Vec<u8>) {
        let mut size = [0u8; 4];
        size[..2].copy_from_slice(&self.columns.to_le_bytes());
        size[2..].copy_from_slice(&self.rows.to_le_bytes());
        frame(out, self.viewer, wire::RESIZE, &size);
        frame(
            out,
            self.viewer,
            wire::FACTS,
            self.display().to_string().as_bytes(),
        );
        frame(out, self.viewer, wire::FOCUS, &[self.focused as u8]);
    }

    fn snapshot(&self, revision: u64) {
        let mut event = CoreEvent::named("snapshot_changed");
        event.revision = Some(revision);
        emit(&self.events, event);
    }

    fn painted(&mut self, revision: u64) {
        if self.stage == Stage::Paint {
            self.stage = Stage::Ready;
            self.deadline = Instant::now() + HEARTBEAT_LIMIT;
            let mut payload = json!({"coreId":self.core_id,"terminalId":self.target.terminal_id,"epoch":self.generation});
            if let Some(id) = &self.target.machine_core_id {
                payload["machineCoreId"] = json!(id);
            }
            self.publish("ready", payload);
        }
        self.snapshot(revision);
    }

    fn write_replies(&self, out: &mut Vec<u8>, replies: &[u8]) -> Result<()> {
        if replies.len() > 256 * 1024 {
            return Err(HerdrProtocol);
        }
        let kind = if self.automatic {
            wire::AUTOMATIC_INPUT
        } else {
            wire::DATA
        };
        for chunk in replies.chunks(32768) {
            frame(out, self.viewer, kind, chunk);
        }
        Ok(())
    }

    fn paint(&mut self, bytes: &[u8], out: &mut Vec<u8>) -> Result<()> {
        let (revision, clipboard) = {
            let mut terminal = self.terminal.lock().expect("terminal state poisoned");
            let revision = terminal.feed(bytes);
            self.write_replies(out, &terminal.drain_pty_writes())?;
            let revision = if terminal.render_hold_remaining_ms().is_none() {
                // Publish this viewer's epoch under the same lock as its first visible frame.
                self.epoch.store(self.generation, Ordering::Release);
                Some(revision)
            } else {
                None
            };
            (revision, terminal.take_clipboard())
        };
        if let Some(text) = clipboard
            && self.stage == Stage::Ready
            && self.focused
        {
            self.publish("clipboard_write", json!({"text":text}));
        }
        if let Some(revision) = revision {
            self.painted(revision);
        }
        Ok(())
    }

    pub fn hold(&self) -> Option<u64> {
        if self.viewer == 0 {
            return None;
        }
        self.terminal
            .lock()
            .expect("terminal state poisoned")
            .render_hold_remaining_ms()
    }

    pub fn tick(&mut self) {
        let revision = {
            let mut terminal = self.terminal.lock().expect("terminal state poisoned");
            let revision = terminal.tick_render_hold();
            if revision.is_some() {
                self.epoch.store(self.generation, Ordering::Release);
            }
            revision
        };
        if let Some(revision) = revision {
            self.painted(revision);
        }
    }

    pub fn consume(&mut self, message: Frame<'_>, out: &mut Vec<u8>) -> Result<()> {
        if message.channel == 0 {
            return self.control(message.body, out);
        }
        if self.closing.contains(&message.channel) {
            // Late output cannot cross the viewer epoch, even if it arrived
            // after the new attach reply. Stop returning credit on this lane.
            if message.kind == wire::CLOSE {
                self.closing.remove(&message.channel);
            }
            return Ok(());
        }
        if message.kind == wire::CLOSE {
            return Err(HerdrProtocolDetail("Herdr Core stream ended"));
        }
        if message.channel == self.inventory.channel {
            let selected = matches!(
                self.stage,
                Stage::CheckOwner | Stage::Attach | Stage::Paint | Stage::Ready
            )
            .then_some(self.target.terminal_id.as_str());
            let changes = self.inventory.events(message.body, selected)?;
            if matches!(self.stage, Stage::Browse | Stage::Ready) && message.body.contains(&b'\n') {
                self.deadline = Instant::now() + HEARTBEAT_LIMIT;
            }
            if changes.registry {
                self.machines(out)?;
            }
            for name in changes.docs {
                self.document(name, out)?;
            }
            if changes.dirty {
                self.publish_rows();
            }
            if self.stage != Stage::Registry {
                for mut alert in changes.alerts {
                    let id = alert["terminalId"].as_str().ok_or(HerdrProtocol)?;
                    if !self.inventory.contains(id) {
                        continue;
                    }
                    if let Some(alias) = alias(id) {
                        if self.checking_registry() {
                            continue;
                        }
                        let Some(owner) = self.layout.connected(alias) else {
                            continue;
                        };
                        alert["machineCoreId"] = json!(owner);
                    }
                    alert["coreId"] = json!(self.core_id);
                    self.publish("herdr_core_status", alert);
                }
            }
            if self.stage == Stage::AwaitCreated
                && self.inventory.contains(&self.target.terminal_id)
            {
                self.attach(out)?;
            }
        } else if message.channel == self.viewer {
            if self.stage == Stage::Paint
                && self.target.machine_core_id.is_some()
                && self.checking_registry()
            {
                return Err(UNAVAILABLE);
            }
            if !message.body.is_empty() {
                self.paint(message.body, out)?;
            }
        } else {
            return Err(HerdrProtocol);
        }
        if !message.body.is_empty() {
            frame(
                out,
                message.channel,
                wire::CREDIT,
                &(message.body.len() as u32).to_le_bytes(),
            );
        }
        Ok(())
    }

    pub fn command(&mut self, command: Command, out: &mut Vec<u8>) -> Result<()> {
        match command {
            Command::HerdrCoreAttach(target)
                if matches!(self.stage, Stage::Browse | Stage::Ready) =>
            {
                if !self.inventory.contains(&target.terminal_id) || !self.layout.owns(&target) {
                    return Err(UNAVAILABLE);
                }
                self.begin(&target.core_id, target.epoch, out)?;
                self.target = target;
                if self.target.machine_core_id.is_some() {
                    self.stage = Stage::CheckOwner;
                    self.machines(out)?;
                } else {
                    self.attach(out)?;
                }
            }
            Command::HerdrCoreCreate(request)
                if matches!(self.stage, Stage::Browse | Stage::Ready) =>
            {
                if !request.valid() || !self.can_create {
                    return Err(HerdrCompatibility);
                }
                self.begin(&request.core_id, request.epoch, out)?;
                if let Some(id) = &request.space_id {
                    let folder = self.layout.local_folder(id).ok_or(UNAVAILABLE)?.to_owned();
                    self.creation = Some((request, folder));
                    self.stage = Stage::CheckSpace;
                    self.document(String::new(), out)?;
                } else {
                    self.create(request, out)?;
                }
            }
            Command::TerminalScroll { rows } if self.stage == Stage::Ready && rows != 0 => {
                let revision = self
                    .terminal
                    .lock()
                    .expect("terminal state poisoned")
                    .scroll(rows);
                self.snapshot(revision);
            }
            Command::Input {
                base64,
                herdr_target_epoch,
                ..
            } => {
                if self.stage != Stage::Ready
                    || herdr_target_epoch != Some(self.generation)
                    || !self.focused
                    || (self.target.machine_core_id.is_some() && self.checking_registry())
                {
                    self.publish("herdr_input_stale",json!({"submittedEpoch":herdr_target_epoch,
                        "currentEpoch":self.epoch.load(Ordering::Acquire), "ready":self.stage==Stage::Ready}));
                } else if let Some(bytes) = decode_input(&base64) {
                    let revision = self
                        .terminal
                        .lock()
                        .expect("terminal state poisoned")
                        .scroll_to_bottom();
                    if let Some(revision) = revision {
                        self.snapshot(revision);
                    }
                    for chunk in bytes.chunks(32768) {
                        frame(out, self.viewer, wire::DATA, chunk);
                    }
                }
            }
            Command::Resize {
                columns,
                rows,
                cell_width,
                cell_height,
            } => {
                self.columns = columns as u16;
                self.rows = rows as u16;
                self.cell = Some([cell_width, cell_height]);
                let mut terminal = self.terminal.lock().expect("terminal state poisoned");
                let revision = terminal.resize_with_metrics(columns, rows, cell_width, cell_height);
                let replies = terminal.drain_pty_writes();
                if self.viewer != 0 {
                    self.geometry(out);
                    self.write_replies(out, &replies)?;
                }
                if self.stage == Stage::Ready {
                    self.snapshot(revision);
                }
            }
            Command::TerminalTheme {
                foreground,
                background,
                cursor,
                ansi,
            } => {
                let theme = TerminalThemeConfig {
                    foreground,
                    background,
                    cursor,
                    ansi,
                };
                let revision = self
                    .terminal
                    .lock()
                    .expect("terminal state poisoned")
                    .set_theme(&theme);
                self.theme = Some(theme);
                if self.viewer != 0 {
                    frame(
                        out,
                        self.viewer,
                        wire::FACTS,
                        self.display().to_string().as_bytes(),
                    );
                }
                if self.stage == Stage::Ready {
                    self.snapshot(revision);
                }
            }
            Command::HerdrDisplay { focused, .. } => {
                self.focused = focused;
                if self.viewer != 0 {
                    frame(out, self.viewer, wire::FOCUS, &[focused as u8]);
                }
            }
            Command::HerdrResume if self.viewer != 0 => self.geometry(out),
            Command::HerdrProbe { nonce } if self.stage == Stage::Ready => {
                self.probe_id =
                    self.request(out, Pending::Probe(nonce), "server.status", json!({}))?;
            }
            _ => {} // Ignore a duplicate selection while another is pending.
        }
        Ok(())
    }

    pub fn close(&self) -> Vec<u8> {
        self.epoch.store(0, Ordering::Release);
        let mut out = Vec::new();
        for channel in [self.viewer, self.inventory.channel] {
            if channel != 0 {
                frame(&mut out, channel, wire::CLOSE, &[]);
            }
        }
        out
    }
}
