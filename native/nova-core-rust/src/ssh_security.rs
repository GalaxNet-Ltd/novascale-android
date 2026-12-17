// NovaScale for Android
// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0

use crate::model::CoreEvent;
use crate::session::{EventSender, emit};
use russh::{Names, Preferred, compression, kex};
use serde_json::{Value, json};
use std::borrow::Cow;

// Keep the existing classical choices, client extensions and host key order.
// The default omits both NIST ML-KEM hybrids, while POST_QUANTUM omits fallback.
const CLIENT_KEX: &[kex::Name] = &[
    kex::MLKEM1024NISTP384_SHA384,
    kex::MLKEM768X25519_SHA256,
    kex::MLKEM768NISTP256_SHA256,
    kex::SNTRUP761X25519_SHA512,
    kex::SNTRUP761X25519_SHA512_OPENSSH,
    kex::CURVE25519,
    kex::CURVE25519_PRE_RFC_8731,
    kex::DH_GEX_SHA256,
    kex::DH_G18_SHA512,
    kex::DH_G17_SHA512,
    kex::DH_G16_SHA512,
    kex::DH_G15_SHA512,
    kex::DH_G14_SHA256,
    kex::EXTENSION_SUPPORT_AS_CLIENT,
    kex::EXTENSION_OPENSSH_STRICT_KEX_AS_CLIENT,
];

// Russh calls the delayed OpenSSH wire name ZLIB_LEGACY. Never offer
// immediate zlib, which would compress the authentication exchange.
const DELAYED: &[compression::Name] = &[compression::ZLIB_LEGACY, compression::NONE];
const UNCOMPRESSED: &[compression::Name] = &[compression::NONE];

pub(crate) fn preferred(enable_compression: bool) -> Preferred {
    Preferred {
        kex: Cow::Borrowed(CLIENT_KEX),
        compression: Cow::Borrowed(if enable_compression {
            DELAYED
        } else {
            UNCOMPRESSED
        }),
        ..Preferred::default()
    }
}

fn compression_name(value: &compression::Compression) -> &'static str {
    match value {
        compression::Compression::None => compression::NONE.as_ref(),
        compression::Compression::ZlibOpenSSH => compression::ZLIB_LEGACY.as_ref(),
        compression::Compression::Zlib => compression::ZLIB.as_ref(),
    }
}

#[derive(Default)]
pub(crate) struct Security {
    first: Option<(kex::Name, bool)>,
    rekeys: u32,
    latest: Option<Value>,
    authenticated: bool,
}

impl Security {
    pub(crate) fn negotiated(&mut self, names: &Names, verified: &str, events: &EventSender) {
        if self.first.is_some() {
            self.rekeys = self.rekeys.saturating_add(1);
        }
        // Strict KEX is signaled only during the initial exchange.
        let (initial, strict) = *self.first.get_or_insert((names.kex, names.strict_kex()));
        self.latest = Some(json!({
            "version": 1,
            "kex": names.kex.as_ref(),
            "initialKex": initial.as_ref(),
            "hostKeyAlgorithm": names.key.as_str(),
            "hostFingerprint": verified,
            "clientCipher": names.client_cipher.as_ref(),
            "serverCipher": names.server_cipher.as_ref(),
            "clientMac": names.client_mac.as_ref(),
            "serverMac": names.server_mac.as_ref(),
            "clientCompression": compression_name(&names.client_compression),
            "serverCompression": compression_name(&names.server_compression),
            "strictKex": strict,
            "rekeyCount": self.rekeys,
        }));
        if self.authenticated {
            self.publish(events, "ssh_security_changed");
        }
    }

    pub(crate) fn authenticated(&mut self, events: &EventSender) {
        self.authenticated = true;
        self.publish(events, "authenticated");
    }

    fn publish(&self, events: &EventSender, kind: &str) {
        let mut event = CoreEvent::named(kind);
        event.payload = self.latest.as_ref();
        emit(events, event);
    }
}

#[cfg(test)]
mod tests;
