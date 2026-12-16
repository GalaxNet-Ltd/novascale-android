// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0

//! Read-only Desktop documents. The alias in a display address is never an
//! authority for routing a request, or a key for retaining a replaced layout.

use super::inventory::{Bounded, Inventory, label};
use super::target::{Attach, alias, local_id, valid_alias, valid_core, valid_folder, valid_id};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::{BTreeMap, HashSet};

pub(super) type Machines = Bounded<Machine, 64>;

#[derive(Deserialize, Serialize)]
pub(super) struct Machine {
    pub name: String,
    pub id: String,
    pub state: String,
    #[serde(default, skip_serializing)]
    temporary: bool,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) struct Space {
    id: String,
    name: String,
    folder: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    machine: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    machine_core_id: Option<String>,
    tabs: Vec<Tab>,
}

#[derive(Serialize)]
struct Tab {
    name: String,
    terminals: Vec<String>,
}

#[derive(Default)]
pub(super) struct Layout {
    machines: BTreeMap<String, Machine>,
    docs: BTreeMap<String, Vec<Space>>,
}

impl Layout {
    pub fn apply_machines(&mut self, core: &str, machines: Option<Machines>) {
        self.machines.clear();
        let mut ids = HashSet::new();
        for m in machines.into_iter().flat_map(|v| v.0) {
            if !valid_alias(&m.name)
                || !valid_core(&m.id)
                || m.id == core
                || !ids.insert(m.id.clone())
                || self.machines.contains_key(&m.name)
                || !matches!(
                    m.state.as_str(),
                    "connected" | "connecting" | "unreachable" | "needs_login"
                )
            {
                // Never pick the first or last owner of an ambiguous registration.
                self.machines.clear();
                break;
            }
            self.machines.insert(m.name.clone(), m);
        }
        // A conflicting human alias could shadow a persistent id in a
        // relay request. Check even entries hidden from the picker.
        if self
            .machines
            .iter()
            .any(|(alias, m)| alias == core || (ids.contains(alias) && m.id != *alias))
        {
            self.machines.clear();
        }
        self.machines.retain(|_, m| !m.temporary);
        self.docs.retain(|alias, spaces| {
            alias.is_empty()
                || self.machines.get(alias).is_some_and(|m| {
                    m.state == "connected"
                        && spaces
                            .iter()
                            .all(|s| s.machine_core_id.as_ref() == Some(&m.id))
                })
        });
    }

    pub fn machines(&self) -> Vec<&Machine> {
        self.machines.values().collect()
    }

    pub fn registered(&self, name: &str) -> Option<&str> {
        self.machines.get(name).map(|m| m.id.as_str())
    }

    pub fn connected(&self, name: &str) -> Option<&str> {
        self.machines
            .get(name)
            .filter(|m| m.state == "connected")
            .map(|m| m.id.as_str())
    }

    pub fn owns(&self, target: &Attach) -> bool {
        target.valid()
            && alias(&target.terminal_id).and_then(|a| self.connected(a))
                == target.machine_core_id.as_deref()
    }

    pub fn local_folder(&self, id: &str) -> Option<&str> {
        self.docs
            .get("")?
            .iter()
            .find(|s| s.id == id)
            .map(|s| s.folder.as_str())
    }

    pub fn spaces(&self) -> Vec<&Space> {
        self.docs.values().flatten().collect()
    }

    pub fn index(&self) -> BTreeMap<&str, &str> {
        let mut index = BTreeMap::new();
        for space in self.docs.values().flatten() {
            for id in space.tabs.iter().flat_map(|tab| &tab.terminals) {
                index.entry(id.as_str()).or_insert(space.id.as_str());
            }
        }
        index
    }

    pub fn update(&mut self, machine: String, value: Option<Value>, inventory: &Inventory) {
        self.docs.remove(&machine);
        let Some(rows) = value
            .as_ref()
            .and_then(|v| v.get("spaces"))
            .and_then(Value::as_array)
        else {
            return;
        };
        let owner = self.connected(&machine).map(str::to_owned);
        if !machine.is_empty() && owner.is_none() {
            return;
        }
        // Bound the aggregate, including independent remote documents.
        let mut count = self.docs.values().map(Vec::len).sum::<usize>();
        let mut tabs = self
            .docs
            .values()
            .flatten()
            .map(|s| s.tabs.len())
            .sum::<usize>();
        let mut refs = self
            .docs
            .values()
            .flatten()
            .flat_map(|s| &s.tabs)
            .map(|t| t.terminals.len())
            .sum::<usize>();
        let mut output = vec![];
        let mut known = HashSet::new();
        for row in rows {
            let Some(id) = row["id"].as_str().filter(|s| valid_id(s)) else {
                continue;
            };
            if !known.insert(id) {
                return;
            }
            count += 1;
            if count > 128 {
                return;
            }
            let folder = row["folder"]
                .as_str()
                .filter(|s| valid_folder(s))
                .unwrap_or("");
            let mut name = label(row["name"].as_str());
            if name.is_empty() {
                name = label(folder.rsplit('/').find(|s| !s.is_empty()));
            }
            if name.is_empty() {
                name = id.to_owned();
            }
            let mut space = Space {
                id: id.to_owned(),
                name,
                folder: folder.to_owned(),
                machine: owner.as_ref().map(|_| machine.clone()),
                machine_core_id: owner.clone(),
                tabs: vec![],
            };
            for (n, tab) in row["tabs"].as_array().into_iter().flatten().enumerate() {
                tabs += 1;
                if tabs > 512 {
                    return;
                }
                let mut name = label(tab["name"].as_str());
                if name.is_empty() {
                    name = (n + 1).to_string();
                }
                let mut terminals = vec![];
                collect(&tab["root"], &machine, inventory, &mut terminals, 0);
                refs += terminals.len();
                if refs > 1024 {
                    return;
                }
                space.tabs.push(Tab { name, terminals });
            }
            output.push(space);
        }
        self.docs.insert(machine, output);
    }
}

fn collect(
    node: &Value,
    machine: &str,
    inventory: &Inventory,
    out: &mut Vec<String>,
    depth: usize,
) {
    if depth > 32 || out.len() >= 128 {
        return;
    }
    let add = |node: &Value, out: &mut Vec<String>| {
        let Some(id) = node["content"]["terminal"]
            .as_str()
            .filter(|id| local_id(id))
        else {
            return;
        };
        let address = if machine.is_empty() {
            id.to_string()
        } else {
            format!("{machine}/{id}")
        };
        if out.len() < 128 && inventory.contains(&address) && !out.contains(&address) {
            out.push(address);
        }
    };
    if node["type"] == "block" {
        add(node, out);
    }
    for child in node["children"].as_array().into_iter().flatten() {
        collect(child, machine, inventory, out, depth + 1);
    }
    for floating in node["floating"].as_array().into_iter().flatten() {
        add(floating, out);
    }
}
