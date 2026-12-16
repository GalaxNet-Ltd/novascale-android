// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0

use serde::Deserialize;

pub(super) fn valid_id(s: &str) -> bool {
    !s.is_empty()
        && s.len() <= 256
        && !s.chars().any(|c| {
            c.is_control() || matches!(c, '\u{202a}'..='\u{202e}' | '\u{2066}'..='\u{2069}')
        })
}

pub(super) fn valid_core(s: &str) -> bool {
    valid_id(s) && !s.contains('/') && !s.chars().any(char::is_whitespace)
}

pub(super) fn valid_folder(s: &str) -> bool {
    s.starts_with('/') && s.len() < 4096 && !s.chars().any(char::is_control)
}

pub(super) fn valid_alias(s: &str) -> bool {
    (1..=32).contains(&s.len())
        && s.bytes()
            .all(|c| c.is_ascii_alphanumeric() || b"-._".contains(&c))
}

/// Generation 1 terminal identifiers have a decimal leading digit and a
/// restricted alphabet thereafter. Never fall back to a terminal's name.
pub(super) fn local_id(s: &str) -> bool {
    let bytes = s.as_bytes();
    (2..=9).contains(&bytes.len())
        && bytes[0] == b't'
        && (b'1'..=b'9').contains(&bytes[1])
        && bytes[2..]
            .iter()
            .all(|b| b"0123456789bcdfghjkmnpqrstvwxyz".contains(b))
}

pub(super) fn alias(s: &str) -> Option<&str> {
    let (alias, id) = s.split_once('/')?;
    (valid_alias(alias) && local_id(id)).then_some(alias)
}

#[derive(Debug, Deserialize, Default)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub(crate) struct Attach {
    pub core_id: String,
    pub terminal_id: String,
    pub machine_core_id: Option<String>,
    #[serde(default)]
    pub epoch: u64,
}

impl Attach {
    pub fn valid(&self) -> bool {
        valid_core(&self.core_id)
            && match &self.machine_core_id {
                None => local_id(&self.terminal_id),
                Some(id) => {
                    valid_core(id) && id != &self.core_id && alias(&self.terminal_id).is_some()
                }
            }
    }
    pub fn wire_address(&self) -> Option<String> {
        if !self.valid() {
            return None;
        }
        Some(match &self.machine_core_id {
            Some(id) => format!("{id}/{}", self.terminal_id.split_once('/')?.1),
            None => self.terminal_id.clone(),
        })
    }
}

#[derive(Debug, Deserialize, Default)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub(crate) struct Creation {
    pub core_id: String,
    pub name: Option<String>,
    pub cwd: Option<String>,
    pub space_id: Option<String>,
    #[serde(default)]
    pub epoch: u64,
}

impl Creation {
    pub fn valid(&self) -> bool {
        valid_core(&self.core_id)
            && self.name.as_ref().is_none_or(|s| {
                (1..=32).contains(&s.len())
                    && s.bytes().all(|b| {
                        b.is_ascii_lowercase() || b.is_ascii_digit() || b"-._".contains(&b)
                    })
            })
            && self.cwd.as_deref().is_none_or(valid_folder)
            && self.space_id.as_deref().is_none_or(valid_id)
    }
}
