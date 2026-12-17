// Copyright (C) 2026 NovaScale contributors. SPDX-License-Identifier: Apache-2.0
//! Test the packaged Android client against one offered exchange at a time.
//! The loopback fixture exposes no commands, channels, accounts or files.

use russh::keys::ssh_key::{Algorithm, HashAlg, PrivateKey};
use russh::{Preferred, compression, kex, server};
use std::{borrow::Cow, process::Command, sync::Arc, time::Duration};
use tokio::{net::TcpListener, time::timeout};

struct Fixture;

impl server::Handler for Fixture {
    type Error = russh::Error;

    async fn auth_none(&mut self, user: &str) -> Result<server::Auth, Self::Error> {
        Ok(if user == "fixture" {
            server::Auth::Accept
        } else {
            server::Auth::reject()
        })
    }
}

#[test]
#[ignore = "requires NOVA_SSH_ANDROID_SERIAL and installed community debug APKs"]
fn packaged_client() {
    let serial = std::env::var("NOVA_SSH_ANDROID_SERIAL").unwrap();
    let adb = || {
        let mut command = Command::new("adb");
        command.args(["-s", &serial]);
        command
    };
    let runtime = tokio::runtime::Runtime::new().unwrap();
    let host = PrivateKey::random(&mut rand::rng(), Algorithm::Ed25519).unwrap();
    let fingerprint = host.fingerprint(HashAlg::Sha256).to_string();
    let listener = runtime.block_on(TcpListener::bind("127.0.0.1:0")).unwrap();
    let port = listener.local_addr().unwrap().port().to_string();
    let endpoint = format!("tcp:{port}");
    let server = runtime.spawn(async move {
        for exchange in [
            kex::CURVE25519,
            kex::MLKEM1024NISTP384_SHA384,
            kex::MLKEM768X25519_SHA256,
            kex::MLKEM768NISTP256_SHA256,
            kex::SNTRUP761X25519_SHA512,
            kex::SNTRUP761X25519_SHA512_OPENSSH,
        ] {
            let config = Arc::new(server::Config {
                keys: vec![host.clone()],
                preferred: Preferred {
                    compression: Cow::Borrowed(&[compression::NONE]),
                    kex: Cow::Owned(vec![
                        exchange,
                        kex::EXTENSION_SUPPORT_AS_SERVER,
                        kex::EXTENSION_OPENSSH_STRICT_KEX_AS_SERVER,
                    ]),
                    ..Default::default()
                },
                ..Default::default()
            });
            for _ in 0..4 {
                let (socket, _) = timeout(Duration::from_secs(30), listener.accept())
                    .await
                    .unwrap()
                    .unwrap();
                socket.set_nodelay(true).unwrap();
                let session = server::run_stream(config.clone(), socket, Fixture)
                    .await
                    .unwrap();
                // Android closes as soon as it receives the authenticated event.
                let _ = timeout(Duration::from_secs(10), session).await.unwrap();
            }
        }
    });
    assert!(
        adb()
            .args(["reverse", "--no-rebind", &endpoint, &endpoint])
            .status()
            .unwrap()
            .success()
    );
    let result = adb().args(["shell", "am", "instrument", "-w", "-e", "suite", "ssh-key-kex",
        "-e", "sshPort", &port, "-e", "sshFingerprint", &fingerprint,
        "cc.galaxnet.novascale.community.debug.test/cc.galaxnet.novascale.browser.ProxyInstrumentation"
    ]).output();
    let _ = adb().args(["reverse", "--remove", &endpoint]).status();
    let result = result.unwrap();
    let output = String::from_utf8_lossy(&result.stdout);
    println!("{output}");
    assert!(result.status.success() && output.contains("PASS: ssh-key-kex"));
    runtime.block_on(server).unwrap();
}
