// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0

use super::layout::Layout;
use super::target::{alias, local_id, valid_alias, valid_folder, valid_id};
use super::{Result, SessionError::HerdrProtocol, wire::MAX_JSON};
use serde::{
    Deserialize, Deserializer, Serialize,
    de::{Error, IgnoredAny, MapAccess, SeqAccess, Visitor},
};
use serde_json::{Value, json};
use std::collections::{BTreeMap, BTreeSet, HashSet};
use std::fmt;

const LIMIT: usize = 1024;
pub(super) type Snapshot = Bounded<Record, LIMIT>;

/// Enforce collection cardinality *while* reading it. Tiny empty JSON objects
/// can otherwise expand to many megabytes of mostly absent fields.
pub(super) struct Bounded<T, const N: usize>(pub Vec<T>);
impl<'de, T: Deserialize<'de>, const N: usize> Deserialize<'de> for Bounded<T, N> {
    fn deserialize<D: Deserializer<'de>>(d: D) -> std::result::Result<Self, D::Error> {
        struct Rows<T, const N: usize>(std::marker::PhantomData<T>);
        impl<'de, T: Deserialize<'de>, const N: usize> Visitor<'de> for Rows<T, N> {
            type Value = Bounded<T, N>;
            fn expecting(&self, f: &mut fmt::Formatter) -> fmt::Result {
                f.write_str("a bounded inventory")
            }
            fn visit_seq<A: SeqAccess<'de>>(
                self,
                mut seq: A,
            ) -> std::result::Result<Self::Value, A::Error> {
                let mut items = Vec::new();
                while let Some(item) = seq.next_element()? {
                    if items.len() == N {
                        return Err(A::Error::custom("too many records"));
                    }
                    items.push(item);
                }
                Ok(Bounded(items))
            }
        }
        d.deserialize_seq(Rows::<T, N>(std::marker::PhantomData))
    }
}

#[derive(Default, Deserialize)]
#[serde(default)]
pub(super) struct Record {
    pub address: String,
    state: String,
    reason: Option<String>,
    name: Option<String>,
    title: Option<String>,
    cwd: Option<String>,
    foreground: Option<Foreground>,
    labels: Option<Labels>,
    status: Option<Status>,
    #[serde(deserialize_with = "read_records")]
    records: BTreeMap<String, Status>,
}

// Programs can issue a large number of named reports. Bound both the
// deserializer and the per-terminal baseline. The root is stored separately.
fn read_records<'de, D: Deserializer<'de>>(
    d: D,
) -> std::result::Result<BTreeMap<String, Status>, D::Error> {
    struct Reports;
    impl<'de> Visitor<'de> for Reports {
        type Value = BTreeMap<String, Status>;
        fn expecting(&self, f: &mut fmt::Formatter) -> fmt::Result {
            f.write_str("status records by id")
        }
        fn visit_map<A: MapAccess<'de>>(
            self,
            mut map: A,
        ) -> std::result::Result<Self::Value, A::Error> {
            let mut records = BTreeMap::new();
            while let Some(key) = map.next_key::<String>()? {
                if records.len() >= 32 || !valid_id(&key) || records.contains_key(&key) {
                    map.next_value::<IgnoredAny>()?;
                    continue;
                }
                records.insert(key, map.next_value()?);
            }
            Ok(records)
        }
    }
    d.deserialize_map(Reports)
}

#[derive(Deserialize)]
struct Foreground {
    cwd: Option<String>,
}

#[derive(Deserialize)]
struct Labels {
    #[serde(rename = "herdr.space")]
    space: Option<String>,
}

impl Record {
    pub fn live(&self) -> bool {
        self.state == "live"
            && self.reason.is_none()
            && (local_id(&self.address) || alias(&self.address).is_some())
    }
}

#[derive(Deserialize)]
struct Notification {
    jsonrpc: String,
    method: String,
    params: Parameters,
}

#[derive(Deserialize)]
struct Parameters {
    seq: u64,
    #[serde(rename = "type")]
    kind: Option<String>,
    terminal: Option<String>,
    machine: Option<String>,
    data: Option<Record>,
    terminals: Option<Snapshot>,
}

pub(super) fn label(value: Option<&str>) -> String {
    value
        .unwrap_or_default()
        .chars()
        .filter(|c| {
            !c.is_control() && !matches!(*c, '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}')
        })
        .take(128)
        .collect::<String>()
        .trim()
        .to_owned()
}

#[derive(Deserialize, Serialize, Default, PartialEq, Eq)]
#[serde(default)]
struct Status {
    state: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    kind: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    app: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    title: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    msg: Option<String>,
}

impl Status {
    fn sanitize(&mut self) {
        for field in [
            &mut self.app,
            &mut self.title,
            &mut self.msg,
            &mut self.kind,
        ] {
            let value = label(field.as_deref());
            *field = (!value.is_empty()).then_some(value);
        }
    }
    fn priority(&self) -> u8 {
        match self.state.as_str() {
            "blocked" => 5,
            "error" => 4,
            "done" => 3,
            "working" => 2,
            "idle" => 1,
            _ => 0,
        }
    }
    fn reason(&self) -> Option<&'static str> {
        Some(match self.state.as_str() {
            "done" => "completed",
            "error" => "failed",
            "blocked" => match self.kind.as_deref() {
                Some("permission") => "permission",
                Some("auth") => "auth",
                Some("question") => "question",
                _ => "attention",
            },
            _ => return None,
        })
    }
}

#[derive(Default)]
struct Entry {
    owner: Option<String>,
    name: String,
    title: String,
    cwd: Option<String>,
    foreground: Option<String>,
    space_id: Option<String>,
    status: Option<Status>,
    // Retain just the semantic baseline, never an unbounded transcript.
    states: BTreeMap<String, &'static str>,
}

impl Entry {
    fn replace_status(
        &mut self,
        id: &str,
        row: &mut Record,
        mut alerts: Option<&mut Vec<Value>>,
    ) -> bool {
        let mut states = BTreeMap::new();
        let mut best = None::<Status>;
        let statuses = row
            .status
            .take()
            .map(|v| (String::new(), v))
            .into_iter()
            .chain(std::mem::take(&mut row.records));
        for (key, mut status) in statuses {
            if status.priority() == 0 {
                continue;
            }
            status.sanitize();
            if let Some(reason) = status.reason() {
                if self.states.get(&key).copied() != Some(reason)
                    && let Some(out) = alerts.as_deref_mut()
                    && out.len() < 8
                {
                    let mut alert = json!({"terminalId":id,"recordId":key,"reason":reason});
                    for (field, text) in [
                        ("title", &status.title),
                        ("app", &status.app),
                        ("msg", &status.msg),
                    ] {
                        if let Some(text) = text {
                            alert[field] = json!(text);
                        }
                    }
                    out.push(alert);
                }
                states.insert(key, reason);
            }
            if best
                .as_ref()
                .is_none_or(|s| status.priority() > s.priority())
            {
                best = Some(status);
            }
        }
        self.states = states;
        let changed = self.status != best;
        self.status = best;
        changed
    }
}

#[derive(Default)]
pub(super) struct Changes {
    pub dirty: bool,
    pub registry: bool,
    pub docs: BTreeSet<String>,
    pub alerts: Vec<Value>,
}

#[derive(Default)]
pub(super) struct Inventory {
    pub channel: u32,
    pub seq: u64,
    rows: BTreeMap<String, Entry>,
    partial: Vec<u8>,
}

impl Inventory {
    pub fn contains(&self, id: &str) -> bool {
        self.rows.contains_key(id)
    }
    pub fn ids(&self) -> HashSet<String> {
        self.rows.keys().cloned().collect()
    }

    /// Once a row is associated with a registration, never relabel its
    /// metadata (or a saved pin) as belonging to an alias's new owner. A
    /// fresh created event or missed snapshot can supply the new row.
    pub fn bind_registry(&mut self, layout: &Layout) {
        self.rows.retain(|id, entry| {
            let Some(alias) = alias(id) else { return true };
            let Some(owner) = layout.registered(alias) else {
                return false;
            };
            if let Some(prior) = &entry.owner {
                return prior == owner;
            }
            entry.owner = Some(owner.to_owned());
            true
        });
    }

    pub fn rows(&self, layout: &Layout, compact: bool) -> Vec<Value> {
        let spaces = layout.index();
        self.rows
            .iter()
            .filter_map(|(id, entry)| {
                let display = [&entry.name, &entry.title]
                    .into_iter()
                    .find(|s| !s.is_empty())
                    .unwrap_or(id);
                let mut row = json!({"id":id,"label":display});
                if let Some(alias) = alias(id) {
                    let owner = layout.connected(alias)?;
                    if entry.owner.as_deref() != Some(owner) {
                        return None;
                    }
                    row["machineCoreId"] = json!(owner);
                }
                if !compact {
                    if !entry.title.is_empty() {
                        row["title"] = json!(entry.title);
                    }
                    if let Some(cwd) = entry.foreground.as_ref().or(entry.cwd.as_ref()) {
                        row["cwd"] = json!(cwd);
                    }
                    if let Some(space) = spaces
                        .get(id.as_str())
                        .copied()
                        .or(entry.space_id.as_deref())
                    {
                        row["spaceId"] = json!(space);
                    }
                    if let Some(status) = &entry.status {
                        row["status"] = json!(status);
                    }
                }
                Some(row)
            })
            .collect()
    }

    pub fn reset(&mut self, seq: u64, snapshot: Snapshot) -> Result<()> {
        self.seq = seq;
        self.rows.clear();
        let mut seen = HashSet::new();
        for row in snapshot.0 {
            if !seen.insert(row.address.clone()) {
                return Err(HerdrProtocol);
            }
            self.upsert(row)?;
        }
        Ok(())
    }

    fn upsert(&mut self, mut row: Record) -> Result<()> {
        if (!local_id(&row.address) && alias(&row.address).is_none())
            || !matches!(row.state.as_str(), "live" | "finished")
        {
            return Err(HerdrProtocol);
        }
        if row.live() {
            let mut entry = Entry::default();
            entry.replace_status("", &mut row, None);
            entry.name = label(row.name.as_deref());
            entry.title = label(row.title.as_deref());
            entry.cwd = row.cwd.filter(|s| valid_folder(s));
            entry.foreground = row
                .foreground
                .and_then(|f| f.cwd)
                .filter(|s| valid_folder(s));
            entry.space_id = row.labels.and_then(|l| l.space).filter(|s| valid_id(s));
            self.rows.insert(row.address, entry);
            if self.rows.len() > LIMIT {
                return Err(HerdrProtocol);
            }
        } else {
            self.rows.remove(&row.address);
        }
        Ok(())
    }

    /// A message may span several DATA frames. One frame may also contain
    /// multiple ordered transitions, even for one terminal.
    pub fn events(&mut self, bytes: &[u8], selected: Option<&str>) -> Result<Changes> {
        let mut changes = Changes::default();
        for chunk in bytes.split_inclusive(|b| *b == b'\n') {
            if self.partial.len().saturating_add(chunk.len()) > MAX_JSON {
                return Err(HerdrProtocol);
            }
            self.partial.extend_from_slice(chunk);
            if self.partial.last() != Some(&b'\n') {
                continue;
            }
            let event: Notification =
                serde_json::from_slice(&self.partial).map_err(|_| HerdrProtocol)?;
            self.partial.clear();
            if event.jsonrpc != "2.0" {
                return Err(HerdrProtocol);
            }
            let p = event.params;
            match event.method.as_str() {
                "missed" if p.seq >= self.seq => {
                    self.reset(p.seq, p.terminals.ok_or(HerdrProtocol)?)?;
                    if selected.is_some_and(|id| !self.contains(id)) {
                        return Err(HerdrProtocol);
                    }
                    changes.dirty = true;
                    changes.registry = true;
                    changes.docs.insert(String::new());
                    changes.alerts.clear();
                }
                "event" if p.seq > self.seq => {
                    if self.seq.checked_add(1) != Some(p.seq) {
                        return Err(HerdrProtocol);
                    }
                    self.seq = p.seq;
                    self.apply(p, selected, &mut changes)?;
                }
                "heartbeat" if p.seq > self.seq => return Err(HerdrProtocol),
                "heartbeat" | "event" | "missed" => {}
                _ => return Err(HerdrProtocol),
            }
        }
        Ok(changes)
    }

    fn apply(
        &mut self,
        p: Parameters,
        selected: Option<&str>,
        changes: &mut Changes,
    ) -> Result<()> {
        let kind = p.kind.as_deref().unwrap_or("");
        if kind == "machine" {
            changes.registry = true;
            return Ok(());
        }
        if kind == "doc" {
            if p.data.and_then(|r| r.name).as_deref() == Some("herdr-app") {
                let name = p.machine.unwrap_or_default();
                if (name.is_empty() || valid_alias(&name)) && changes.docs.len() <= 64 {
                    changes.docs.insert(name);
                }
            }
            return Ok(());
        }
        let Some(id) = p.terminal else { return Ok(()) };
        if !local_id(&id) && alias(&id).is_none() {
            return Ok(());
        }
        match kind {
            "created" | "restarted" => {
                if selected == Some(&id) {
                    return Err(HerdrProtocol);
                }
                let row = p.data.ok_or(HerdrProtocol)?;
                if row.address != id {
                    return Err(HerdrProtocol);
                }
                changes.registry |= alias(&id).is_some();
                self.upsert(row)?;
                changes.dirty = true;
            }
            "finished" | "removed" | "lost" => {
                if selected == Some(&id) {
                    return Err(HerdrProtocol);
                }
                changes.dirty |= self.rows.remove(&id).is_some();
            }
            _ => {
                let Some(entry) = self.rows.get_mut(&id) else {
                    return Ok(());
                };
                match kind {
                    "title" => {
                        let title = label(p.data.and_then(|r| r.title).as_deref());
                        changes.dirty |= entry.title != title;
                        entry.title = title;
                    }
                    "foreground" => {
                        let cwd = p.data.and_then(|r| r.cwd).filter(|s| valid_folder(s));
                        changes.dirty |= entry.foreground != cwd;
                        entry.foreground = cwd;
                    }
                    "labels" => {
                        let space = p
                            .data
                            .and_then(|r| r.labels)
                            .and_then(|l| l.space)
                            .filter(|s| valid_id(s));
                        changes.dirty |= entry.space_id != space;
                        entry.space_id = space;
                    }
                    "status" => {
                        let mut row = p.data.ok_or(HerdrProtocol)?;
                        let previous = changes.alerts.len();
                        changes.dirty |=
                            entry.replace_status(&id, &mut row, Some(&mut changes.alerts));
                        for alert in &mut changes.alerts[previous..] {
                            alert["sequence"] = json!(p.seq);
                        }
                    }
                    _ => {}
                }
            }
        }
        Ok(())
    }
}
