// NovaScale for Android
// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0

use super::*;
use crate::model::{Authentication, StartRequest};
use crate::session::{SessionError, connect_authenticated, runtime};
use russh::keys::ssh_key::{Algorithm, HashAlg, LineEnding, PrivateKey, PublicKey};
use russh::{Disconnect, server};
use std::os::unix::net::UnixStream;
use std::sync::{Arc, Mutex, mpsc};
use std::time::Duration;
use tokio::time::{sleep, timeout};

struct Fixture(PublicKey);

impl server::Handler for Fixture {
    type Error = russh::Error;

    async fn auth_publickey(
        &mut self,
        user: &str,
        key: server::VerifiedPublicKey<'_>,
    ) -> Result<server::Auth, Self::Error> {
        Ok(if user == "fixture" && *key.public_key == self.0 {
            server::Auth::Accept
        } else {
            server::Auth::reject()
        })
    }
}

#[derive(Clone, Copy)]
enum Trust {
    Verified,
    Missing,
    Changed,
    MismatchedIdentity,
    NoCommonKex,
}

async fn exercise(offers: &[kex::Name], expected: kex::Name, trust: Trust) {
    // The russh server fixture does not activate delayed compression after
    // authentication. Exercise that path with real sshd and Paramiko below.
    exercise_compression(offers, expected, trust, None, UNCOMPRESSED).await;
}

async fn exercise_compression(
    offers: &[kex::Name],
    expected: kex::Name,
    trust: Trust,
    compression_enabled: Option<bool>,
    server_compression: &'static [compression::Name],
) {
    let host = PrivateKey::random(&mut rand::rng(), Algorithm::Ed25519).unwrap();
    let pin = host.fingerprint(HashAlg::Sha256).to_string();
    let user_key = PrivateKey::random(&mut rand::rng(), Algorithm::Ed25519).unwrap();
    let (local, remote) = UnixStream::pair().unwrap();
    remote.set_nonblocking(true).unwrap();
    let remote = tokio::net::UnixStream::from_std(remote).unwrap();
    let mut list = offers.to_vec();
    list.extend([
        kex::EXTENSION_SUPPORT_AS_SERVER,
        kex::EXTENSION_OPENSSH_STRICT_KEX_AS_SERVER,
    ]);
    let config = server::Config {
        keys: vec![host],
        preferred: Preferred {
            kex: Cow::Owned(list),
            compression: Cow::Borrowed(server_compression),
            ..Default::default()
        },
        ..Default::default()
    };
    let fixture = Fixture(user_key.public_key().clone());
    let server = tokio::spawn(async move {
        if let Ok(session) = server::run_stream(Arc::new(config), remote, fixture).await {
            let _ = session.await;
        }
    });
    let mut request = json!({
        "host":"fixture","username":"fixture","authentication":{"type":"none"}
    });
    if let Some(enabled) = compression_enabled {
        request["compression"] = json!(enabled);
    }
    let mut request: StartRequest = serde_json::from_value(request).unwrap();
    request.expected_host_key = match trust {
        Trust::Missing => None,
        Trust::Changed => Some(user_key.fingerprint(HashAlg::Sha256).to_string()),
        _ => Some(pin.clone()),
    };
    request.authentication = Authentication::ManagedKey {
        fingerprint: if matches!(trust, Trust::MismatchedIdentity) {
            pin.clone()
        } else {
            user_key.fingerprint(HashAlg::Sha256).to_string()
        },
        private_key: user_key
            .to_openssh(LineEnding::LF)
            .unwrap()
            .as_bytes()
            .to_vec(),
    };
    let (sender, receiver) = mpsc::channel();
    let slot: Arc<Mutex<Option<String>>> = Arc::default();
    let events = EventSender::Ordinary(sender, slot.clone());
    let result = connect_authenticated(local.into(), &mut request, &events).await;
    let next = || serde_json::from_str::<Value>(&receiver.try_recv().unwrap()).unwrap();
    match trust {
        Trust::Verified => {
            let session = result.unwrap();
            assert!(matches!(request.authentication, Authentication::None));
            assert_eq!(next()["type"], "connected");
            let authenticated = next();
            assert_eq!(authenticated["type"], "authenticated");
            let payload = &authenticated["payload"];
            assert_eq!(payload["version"], 1);
            assert_eq!(payload["kex"], expected.as_ref());
            assert_eq!(payload["initialKex"], expected.as_ref());
            assert_eq!(payload["strictKex"], true);
            assert_eq!(payload["hostFingerprint"], pin);
            assert_eq!(payload["hostKeyAlgorithm"], "ssh-ed25519");
            assert_eq!(payload["rekeyCount"], 0);
            for direction in ["client", "server"] {
                assert_eq!(payload[format!("{direction}Compression")], "none");
                assert!(payload[format!("{direction}Cipher")].is_string());
                assert!(payload[format!("{direction}Mac")].is_string());
            }
            session.rekey_soon().await.unwrap();
            while receiver.try_recv().is_err() {
                sleep(Duration::from_millis(5)).await;
            }
            let event: Value = serde_json::from_str(&slot.lock().unwrap().take().unwrap()).unwrap();
            assert_eq!(event["type"], "ssh_security_changed");
            let mut expected = payload.clone();
            expected["rekeyCount"] = json!(1);
            assert_eq!(event["payload"], expected);
            session
                .disconnect(Disconnect::ByApplication, "done", "en")
                .await
                .unwrap();
        }
        Trust::Missing | Trust::Changed => {
            assert!(matches!(result, Err(SessionError::HostKeyRejected)));
            let event = next();
            assert_eq!(
                event["type"],
                if matches!(trust, Trust::Missing) {
                    "host_key_unknown"
                } else {
                    "host_key_changed"
                }
            );
            assert_eq!(event["fingerprint"], pin);
            assert!(event["payload"].is_null());
        }
        Trust::NoCommonKex => assert!(matches!(result, Err(SessionError::Connection))),
        Trust::MismatchedIdentity => {
            assert!(matches!(result, Err(SessionError::InvalidPrivateKey)));
            assert_eq!(next()["type"], "connected");
        }
    }
    assert!(receiver.try_recv().is_err());
    server.abort();
}

#[test]
fn each_hybrid_and_classical_exchange_authenticates_and_rekeys() {
    runtime().unwrap().block_on(async {
        let algorithms = &CLIENT_KEX[..6];
        for algorithm in algorithms {
            timeout(
                Duration::from_secs(20),
                exercise(&[*algorithm], *algorithm, Trust::Verified),
            )
            .await
            .unwrap();
        }
        let reversed = algorithms.iter().copied().rev().collect::<Vec<_>>();
        timeout(
            Duration::from_secs(20),
            exercise(&reversed, kex::MLKEM1024NISTP384_SHA384, Trust::Verified),
        )
        .await
        .unwrap();
    });
}

#[test]
fn deferred_compression_opt_out_and_fallback_survive_rekey() {
    assert_eq!(
        preferred(true).compression.as_ref(),
        &[compression::ZLIB_LEGACY, compression::NONE]
    );
    assert!(compression::Compression::new(&preferred(true).compression[0]).is_deferred());
    assert_eq!(preferred(false).compression.as_ref(), &[compression::NONE]);
    const IMMEDIATE_ONLY_WITH_FALLBACK: &[compression::Name] =
        &[compression::ZLIB, compression::NONE];
    runtime().unwrap().block_on(async {
        for (enabled, offers) in [
            (false, DELAYED),
            (true, UNCOMPRESSED),
            (true, IMMEDIATE_ONLY_WITH_FALLBACK),
        ] {
            timeout(
                Duration::from_secs(8),
                exercise_compression(
                    &[kex::CURVE25519],
                    kex::CURVE25519,
                    Trust::Verified,
                    Some(enabled),
                    offers,
                ),
            )
            .await
            .unwrap();
        }
    });
}

#[test]
fn unverified_or_failed_connections_publish_no_security_event() {
    runtime().unwrap().block_on(async {
        for trust in [
            Trust::Missing,
            Trust::Changed,
            Trust::MismatchedIdentity,
            Trust::NoCommonKex,
        ] {
            let offers = if matches!(trust, Trust::NoCommonKex) {
                &[][..]
            } else {
                &[kex::CURVE25519][..]
            };
            timeout(
                Duration::from_secs(5),
                exercise(offers, kex::CURVE25519, trust),
            )
            .await
            .unwrap();
        }
    });
}

#[test]
#[ignore = "requires /usr/bin/sshd with ML-KEM and SNTRUP, ssh-keygen and a non-root user"]
fn openssh_real_server() {
    use std::fs;
    use std::os::fd::OwnedFd;
    use std::os::unix::fs::PermissionsExt;
    use std::process::{Command, Stdio};
    let user = String::from_utf8(Command::new("id").arg("-un").output().unwrap().stdout).unwrap();
    let user = user.trim();
    assert_ne!(user, "root");
    // OpenSSH checks every ancestor of authorized_keys, including a shared temp root.
    let dir = tempfile::tempdir_in(std::env::home_dir().unwrap()).unwrap();
    fs::set_permissions(dir.path(), fs::Permissions::from_mode(0o700)).unwrap();
    let host = PrivateKey::random(&mut rand::rng(), Algorithm::Ed25519).unwrap();
    let host_path = dir.path().join("host");
    fs::write(
        &host_path,
        host.to_openssh(LineEnding::LF).unwrap().as_bytes(),
    )
    .unwrap();
    fs::set_permissions(&host_path, fs::Permissions::from_mode(0o600)).unwrap();
    let authorized = dir.path().join("authorized_keys");
    let config = dir.path().join("sshd_config");
    let pin = host.fingerprint(HashAlg::Sha256).to_string();
    for (kex, alg) in [
        ("mlkem768x25519-sha256", "ssh-ed25519"),
        ("mlkem768nistp256-sha256", "ecdsa-sha2-nistp384"),
        ("sntrup761x25519-sha512", "ecdsa-sha2-nistp521"),
        ("sntrup761x25519-sha512@openssh.com", "ssh-rsa"),
        ("curve25519-sha256", "ssh-ed25519"),
    ] {
        let bytes = if alg == "ssh-rsa" {
            let rsa_path = dir.path().join("rsa");
            let output = Command::new("ssh-keygen")
                .args([
                    "-q", "-t", "rsa", "-b", "2048", "-a", "1", "-N", "test", "-f",
                ])
                .arg(&rsa_path)
                .output()
                .unwrap();
            assert!(output.status.success());
            crate::ssh_keys::packet("", &fs::read(rsa_path).unwrap(), b"test")
        } else {
            crate::ssh_keys::packet(alg, b"", b"")
        };
        let offset = 4 + u32::from_be_bytes(bytes[..4].try_into().unwrap()) as usize;
        let meta: Value = serde_json::from_slice(&bytes[4..offset]).unwrap();
        let public = meta["publicKey"].as_str().unwrap();
        fs::write(&authorized, format!("restrict {public}\n")).unwrap();
        fs::write(&config, format!("HostKey {}\nAuthorizedKeysFile {}\nAllowUsers {user}\nKexAlgorithms {kex}\nCompression yes\nPasswordAuthentication no\nKbdInteractiveAuthentication no\nDisableForwarding yes\nForceCommand /usr/bin/false\n",host_path.display(), authorized.display())).unwrap();

        // inetd mode uses an existing socket pair. No listener or global server configuration.
        let (client, peer) = UnixStream::pair().unwrap();
        let mut daemon = Command::new("/usr/bin/sshd")
            .args(["-i", "-q", "-f"])
            .arg(&config)
            .stdin(Stdio::from(OwnedFd::from(peer.try_clone().unwrap())))
            .stdout(Stdio::from(OwnedFd::from(peer)))
            .spawn()
            .unwrap();

        let mut request: StartRequest = serde_json::from_value(json!({
            "host":"fixture","username":user,"expectedHostKey":pin,"authentication":{"type":"none"}
        }))
        .unwrap();
        request.authentication = Authentication::ManagedKey {
            fingerprint: meta["fingerprint"].as_str().unwrap().to_owned(),
            private_key: bytes[offset..].to_vec(),
        };
        let (sender, receiver) = mpsc::channel();
        let slot: Arc<Mutex<Option<String>>> = Arc::default();
        let events = EventSender::Ordinary(sender, slot.clone());
        let result = runtime().unwrap().block_on(async {
            let session = connect_authenticated(client.into(), &mut request, &events).await?;
            timeout(Duration::from_secs(5), async {
                session
                    .send_ping()
                    .await
                    .map_err(|_| SessionError::Connection)?;
                session
                    .rekey_soon()
                    .await
                    .map_err(|_| SessionError::Connection)?;
                while slot.lock().unwrap().is_none() {
                    if session.is_closed() {
                        return Err(SessionError::Connection);
                    }
                    sleep(Duration::from_millis(5)).await;
                }
                session
                    .send_ping()
                    .await
                    .map_err(|_| SessionError::Connection)?;
                if session.is_closed() {
                    return Err(SessionError::Connection);
                }
                Ok(())
            })
            .await
            .map_err(|_| SessionError::ConnectionTimeout)??;
            let _ = session
                .disconnect(Disconnect::ByApplication, "done", "en")
                .await;
            Ok::<_, SessionError>(())
        });
        let _ = daemon.kill();
        daemon.wait().unwrap();
        result.unwrap();
        let event: Value = serde_json::from_str(&receiver.try_iter().nth(1).unwrap()).unwrap();
        let rekey: Value = serde_json::from_str(slot.lock().unwrap().as_ref().unwrap()).unwrap();
        assert_eq!(rekey["type"], "ssh_security_changed");
        let mut expected = event["payload"].clone();
        expected["rekeyCount"] = json!(1);
        assert_eq!(rekey["payload"], expected);
        assert_eq!(event["type"], "authenticated");
        assert_eq!(event["payload"]["kex"], kex);
        assert_eq!(event["payload"]["clientCompression"], "zlib@openssh.com");
        assert_eq!(event["payload"]["serverCompression"], "zlib@openssh.com");
        assert_eq!(event["payload"]["hostFingerprint"], pin);
    }
}
