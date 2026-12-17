// NovaScale for Android
// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0

//! Local key operations. Private material never enters the event or JSON channels.

use pkcs8::{EncryptedPrivateKeyInfoRef, SecretDocument, pkcs5};
use russh::keys::ssh_key::{self, Algorithm, EcdsaCurve, HashAlg, Kdf, LineEnding, PrivateKey};
use serde::Serialize;
use zeroize::Zeroizing;

pub(crate) const MAX_KEY_BYTES: usize = 256 * 1024;
pub(crate) const MAX_PASSPHRASE_BYTES: usize = 4096;
const VALIDATION_NAMESPACE: &str = "novascale-local-key-check";

#[derive(Debug, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
enum Failure {
    Invalid,
    Unsupported,
    Encrypted,
    WrongPassphrase,
    TooExpensive,
}

fn generate(name: &str) -> Result<PrivateKey, Failure> {
    let algorithm = match name {
        "ssh-ed25519" => Algorithm::Ed25519,
        "ecdsa-sha2-nistp384" => Algorithm::Ecdsa {
            curve: EcdsaCurve::NistP384,
        },
        "ecdsa-sha2-nistp521" => Algorithm::Ecdsa {
            curve: EcdsaCurve::NistP521,
        },
        _ => return Err(Failure::Unsupported),
    };
    PrivateKey::random(&mut rand::rng(), algorithm).map_err(|_| Failure::Invalid)
}

// Bound work before passing the password to any KDF. The SSH key parser's
// own bcrypt limit (1,048,576) would allow hours of work on a phone.
fn openssh(input: &[u8], passphrase: &[u8]) -> Result<PrivateKey, Failure> {
    let mut decoder =
        pkcs8::der::pem::Decoder::new_detect_wrap(input).map_err(|_| Failure::Invalid)?;
    if decoder.type_label() != "OPENSSH PRIVATE KEY" {
        return Err(Failure::Invalid);
    }
    let mut blob = Zeroizing::new(vec![0u8; decoder.remaining_len()]);
    decoder.decode(&mut blob).map_err(|_| Failure::Invalid)?;
    // ssh-key can recursively decode a certificate inside the public half.
    // Apply russh's own nesting bound before parsing a user-selected file.
    const CERT_MARKER: &[u8] = b"-cert-v01@";
    if blob
        .windows(CERT_MARKER.len())
        .filter(|w| *w == CERT_MARKER)
        .count()
        > 8
    {
        return Err(Failure::Unsupported);
    }
    let key = PrivateKey::from_bytes(&blob).map_err(|error| match error {
        ssh_key::Error::AlgorithmUnknown | ssh_key::Error::AlgorithmUnsupported { .. } => {
            Failure::Unsupported
        }
        _ => Failure::Invalid,
    })?;
    if !key.is_encrypted() {
        return Ok(key);
    }
    match key.kdf() {
        Kdf::Bcrypt {
            rounds: 1..=256,
            salt,
        } if salt.len() <= 1024 => {}
        Kdf::Bcrypt { .. } => return Err(Failure::TooExpensive),
        _ => return Err(Failure::Unsupported),
    }
    if passphrase.is_empty() {
        return Err(Failure::Encrypted);
    }
    key.decrypt(passphrase)
        .map_err(|_| Failure::WrongPassphrase)
}

fn decode_pkcs8(pem: &str, passphrase: &[u8]) -> Result<PrivateKey, Failure> {
    let (label, doc) = SecretDocument::from_pem(pem).map_err(|_| Failure::Invalid)?;
    let doc = match label {
        "PRIVATE KEY" | "EC PRIVATE KEY" => doc,
        "ENCRYPTED PRIVATE KEY" => {
            let encrypted = doc
                .decode_msg::<EncryptedPrivateKeyInfoRef<'_>>()
                .map_err(|_| Failure::Invalid)?;
            let pkcs5::EncryptionScheme::Pbes2(parameters) = &encrypted.encryption_algorithm else {
                return Err(Failure::Unsupported);
            };
            match &parameters.kdf {
                pkcs5::pbes2::Kdf::Pbkdf2(p) if (1..=1_000_000).contains(&p.iteration_count) => {}
                // Memory <= 32 MiB. Limit parallelization as well as N*r.
                pkcs5::pbes2::Kdf::Scrypt(p)
                    if p.cost_parameter.is_power_of_two()
                        && (1..=16).contains(&p.block_size)
                        && (1..=4).contains(&p.parallelization)
                        && p.cost_parameter <= (1 << 18) / u64::from(p.block_size) => {}
                _ => return Err(Failure::TooExpensive),
            }
            if passphrase.is_empty() {
                return Err(Failure::Encrypted);
            }
            encrypted
                .decrypt(passphrase)
                .map_err(|_| Failure::WrongPassphrase)?
        }
        _ => return Err(Failure::Unsupported),
    };
    // Successful PKCS#7 unpadding alone does not confirm the passphrase.
    russh::keys::pkcs8::decode_pkcs8(doc.as_bytes(), None).map_err(|_| {
        if label == "ENCRYPTED PRIVATE KEY" {
            Failure::WrongPassphrase
        } else {
            Failure::Invalid
        }
    })
}

fn import(input: &[u8], passphrase: &[u8]) -> Result<PrivateKey, Failure> {
    let text = std::str::from_utf8(input)
        .map_err(|_| Failure::Invalid)?
        .trim();
    if text.is_empty()
        || text.matches("-----BEGIN ").count() != 1
        || text.matches("-----END ").count() != 1
    {
        return Err(Failure::Invalid);
    }
    if text.starts_with("-----BEGIN OPENSSH PRIVATE KEY-----") {
        return openssh(text.as_bytes(), passphrase);
    }
    // DER key containers are small. Keep oversized integers out of ASN.1
    // conversion and the RSA component checks performed there.
    if text.len() > 16 * 1024 {
        return Err(Failure::TooExpensive);
    }
    if text.starts_with("-----BEGIN RSA PRIVATE KEY-----")
        && text.ends_with("-----END RSA PRIVATE KEY-----")
    {
        let encrypted = text.contains("Proc-Type: 4,ENCRYPTED");
        if encrypted && !text.contains("DEK-Info: AES-128-CBC,") {
            return Err(Failure::Unsupported);
        }
        if encrypted && passphrase.is_empty() {
            return Err(Failure::Encrypted);
        }
        let pass = std::str::from_utf8(passphrase).map_err(|_| Failure::Invalid)?;
        return russh::keys::decode_secret_key(text, encrypted.then_some(pass)).map_err(|_| {
            if encrypted {
                Failure::WrongPassphrase
            } else {
                Failure::Invalid
            }
        });
    }
    decode_pkcs8(text, passphrase)
}

fn check_algorithm(key: &PrivateKey) -> Result<(), Failure> {
    match key.algorithm() {
        Algorithm::Ed25519
        | Algorithm::Ecdsa {
            curve: EcdsaCurve::NistP256 | EcdsaCurve::NistP384 | EcdsaCurve::NistP521,
        } => Ok(()),
        Algorithm::Rsa { .. } => {
            let pair = key.key_data().rsa().ok_or(Failure::Invalid)?;
            let secret = pair.private();
            if pair.public().e().as_bytes().len() > 8
                || [
                    pair.public().n(),
                    secret.d(),
                    secret.iqmp(),
                    secret.p(),
                    secret.q(),
                ]
                .iter()
                .any(|field| field.as_bytes().len() > 1025)
            {
                return Err(Failure::TooExpensive);
            }
            Ok(())
        }
        _ => Err(Failure::Unsupported),
    }
}

/// Only accepts the normalized, unencrypted OpenSSH record produced by this module.
pub(crate) fn managed(bytes: &[u8], fingerprint: &str) -> Option<PrivateKey> {
    if bytes.is_empty() || bytes.len() > MAX_KEY_BYTES {
        return None;
    }
    let key = openssh(bytes, b"").ok()?;
    check_algorithm(&key).ok()?;
    (key.fingerprint(HashAlg::Sha256).to_string() == fingerprint).then_some(key)
}

fn prepare(
    name: &str,
    input: &[u8],
    passphrase: &[u8],
) -> Result<(serde_json::Value, Zeroizing<String>), Failure> {
    if input.len() > MAX_KEY_BYTES || passphrase.len() > MAX_PASSPHRASE_BYTES {
        return Err(Failure::TooExpensive);
    }
    let mut key = if name.is_empty() {
        import(input, passphrase)?
    } else if input.is_empty() && passphrase.is_empty() {
        generate(name)?
    } else {
        return Err(Failure::Invalid);
    };
    check_algorithm(&key)?;
    key.set_comment("");
    let fingerprint = key.fingerprint(HashAlg::Sha256).to_string();
    let encoded = key
        .to_openssh(LineEnding::LF)
        .map_err(|_| Failure::Invalid)?;
    let verified = managed(encoded.as_bytes(), &fingerprint).ok_or(Failure::Invalid)?;
    // Verify actual possession. Matching public fields alone do not prove
    // that the private scalar is the one that generated this public key.
    let sig = verified
        .sign(VALIDATION_NAMESPACE, HashAlg::Sha256, b"")
        .map_err(|_| Failure::Invalid)?;
    verified
        .public_key()
        .verify(VALIDATION_NAMESPACE, b"", &sig)
        .map_err(|_| Failure::Invalid)?;
    let public = verified
        .public_key()
        .to_openssh()
        .map_err(|_| Failure::Invalid)?;
    Ok((
        serde_json::json!({
            "version": 1, "status": "ok", "algorithm": verified.algorithm().as_str(),
            "publicKey": public, "fingerprint": fingerprint,
        }),
        encoded,
    ))
}

// Big-endian header size, UTF-8 public metadata, then the private bytes.
// Allocate once, so growing a Vec cannot leave the key in an abandoned allocation.
pub(crate) fn packet(name: &str, input: &[u8], passphrase: &[u8]) -> Zeroizing<Vec<u8>> {
    encode(prepare(name, input, passphrase))
}

pub(crate) fn size_error() -> Zeroizing<Vec<u8>> {
    encode(Err(Failure::TooExpensive))
}

fn encode(result: Result<(serde_json::Value, Zeroizing<String>), Failure>) -> Zeroizing<Vec<u8>> {
    let (info, private) = result.unwrap_or_else(|error| {
        (
            serde_json::json!({"version": 1, "status": error}),
            Zeroizing::default(),
        )
    });
    let header = info.to_string();
    let mut bytes = Zeroizing::new(Vec::with_capacity(4 + header.len() + private.len()));
    bytes.extend_from_slice(&(header.len() as u32).to_be_bytes());
    bytes.extend_from_slice(header.as_bytes());
    bytes.extend_from_slice(private.as_bytes());
    bytes
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::Value;
    use std::{fs, process::Command};

    fn unpack(packet: &[u8]) -> (Value, &[u8]) {
        let n = u32::from_be_bytes(packet[..4].try_into().unwrap()) as usize;
        let header: Value = serde_json::from_slice(&packet[4..4 + n]).unwrap();
        assert_eq!(header["version"], 1);
        (header, &packet[4 + n..])
    }

    #[test]
    fn generated_keys_round_trip_through_the_actual_login_decoder() {
        for name in ["ssh-ed25519", "ecdsa-sha2-nistp384", "ecdsa-sha2-nistp521"] {
            let bytes = packet(name, b"", b"");
            let (meta, private) = unpack(&bytes);
            assert_eq!(meta["status"], "ok");
            assert_eq!(meta["algorithm"], name);
            let fingerprint = meta["fingerprint"].as_str().unwrap();
            assert_eq!(fingerprint.len(), 50);
            let mut decoded = managed(private, fingerprint).unwrap();
            assert!(managed(private, "SHA256:different").is_none());
            assert_eq!(
                meta["publicKey"],
                decoded.public_key().to_openssh().unwrap()
            );
            assert_eq!(meta["publicKey"].as_str().unwrap().split(' ').count(), 2);
            decoded.set_comment("comment is not part of the identity");
            let pem = decoded.to_openssh(LineEnding::CRLF).unwrap();
            assert_eq!(unpack(&packet("", pem.as_bytes(), b"")).0, meta);
        }
    }

    #[test]
    fn failures_never_return_private_bytes_or_error_details() {
        for (name, value, status) in [
            ("ssh-rsa", b"".as_slice(), "unsupported"),
            ("ecdsa-sha2-nistp256", b"", "unsupported"),
            ("ssh-ed25519", b"ambiguous", "invalid"),
            ("", b"", "invalid"),
            ("", b"ssh-ed25519 AAAA", "invalid"),
            ("", b"-----BEGIN OPENSSH PRIVATE KEY-----\nuntrusted\n-----END OPENSSH PRIVATE KEY-----", "invalid"),
            ("", &[0xff], "invalid"),
            ("", &vec![0;MAX_KEY_BYTES+1], "too_expensive"),
        ] {
            let bytes = packet(name, value, b"");
            let (meta, secret) = unpack(&bytes);
            assert_eq!(meta, serde_json::json!({"version":1,"status":status}));
            assert!(secret.is_empty());
        }
    }

    #[test]
    fn invalid_keypair_is_rejected_even_when_both_public_fields_match() {
        use ssh_key::private::EcdsaKeypair;
        let mut rng = rand::rng();
        let EcdsaKeypair::NistP384 { public, .. } =
            EcdsaKeypair::random(&mut rng, EcdsaCurve::NistP384).unwrap()
        else {
            panic!()
        };
        let EcdsaKeypair::NistP384 { private, .. } =
            EcdsaKeypair::random(&mut rng, EcdsaCurve::NistP384).unwrap()
        else {
            panic!()
        };
        let unrelated = PrivateKey::from(EcdsaKeypair::NistP384 { public, private });
        let pem = unrelated.to_openssh(LineEnding::LF).unwrap();
        assert!(matches!(
            prepare("", pem.as_bytes(), b""),
            Err(Failure::Invalid)
        ));
    }

    #[test]
    #[ignore = "requires OpenSSH ssh-keygen and openssl"]
    fn openssh_and_pkcs_interop() {
        use base64::{Engine, engine::general_purpose::STANDARD};
        use std::os::unix::fs::PermissionsExt;
        let dir = tempfile::tempdir().unwrap();
        fs::set_permissions(dir.path(), fs::Permissions::from_mode(0o700)).unwrap();
        for (i, name) in ["ssh-ed25519", "ecdsa-sha2-nistp384", "ecdsa-sha2-nistp521"]
            .iter()
            .enumerate()
        {
            let path = dir.path().join(format!("generated-{i}"));
            let bytes = packet(name, b"", b"");
            let (info, private) = unpack(&bytes);
            fs::write(&path, private).unwrap();
            fs::set_permissions(&path, fs::Permissions::from_mode(0o600)).unwrap();
            let output = Command::new("ssh-keygen")
                .args(["-y", "-f"])
                .arg(&path)
                .output()
                .unwrap();
            assert!(output.status.success());
            assert_eq!(
                info["publicKey"],
                std::str::from_utf8(&output.stdout).unwrap().trim()
            );
            let output = Command::new("ssh-keygen")
                .args(["-l", "-f"])
                .arg(&path)
                .output()
                .unwrap();
            assert!(output.status.success());
            assert_eq!(
                info["fingerprint"],
                std::str::from_utf8(&output.stdout)
                    .unwrap()
                    .split_whitespace()
                    .nth(1)
                    .unwrap()
            );
        }
        for (name, bits) in [
            ("ed25519", "256"),
            ("ecdsa", "256"),
            ("ecdsa", "384"),
            ("ecdsa", "521"),
            ("rsa", "2048"),
        ] {
            let path = dir.path().join(format!("{name}-{bits}"));
            let output = Command::new("ssh-keygen")
                .args(["-q", "-t", name, "-b", bits, "-a", "1", "-N", "test", "-f"])
                .arg(&path)
                .output()
                .unwrap();
            assert!(output.status.success());
            let pem = fs::read_to_string(&path).unwrap();
            let encoded = pem
                .lines()
                .filter(|line| !line.starts_with('-'))
                .collect::<String>();
            let mut blob = STANDARD.decode(encoded).unwrap();
            // Replace only the bcrypt rounds field, without performing an expensive KDF.
            let pos = blob
                .windows(6)
                .position(|chunk| chunk == b"bcrypt")
                .unwrap()
                + 6
                + 4
                + 4
                + 16;
            assert_eq!(&blob[pos..pos + 4], &1_u32.to_be_bytes());
            blob[pos..pos + 4].copy_from_slice(&257_u32.to_be_bytes());
            let expensive = PrivateKey::from_bytes(&blob)
                .unwrap()
                .to_openssh(LineEnding::LF)
                .unwrap();
            assert!(matches!(
                prepare("", expensive.as_bytes(), b"test"),
                Err(Failure::TooExpensive)
            ));
            assert!(matches!(
                prepare("", pem.as_bytes(), b""),
                Err(Failure::Encrypted)
            ));
            assert!(matches!(
                prepare("", pem.as_bytes(), b"wrong"),
                Err(Failure::WrongPassphrase)
            ));
            let (info, _) = prepare("", pem.as_bytes(), b"test").unwrap();
            let public = fs::read_to_string(path.with_extension("pub")).unwrap();
            assert_eq!(
                info["publicKey"],
                public
                    .split_whitespace()
                    .take(2)
                    .collect::<Vec<_>>()
                    .join(" ")
            );
            if name == "rsa" || name == "ecdsa" {
                let output = Command::new("ssh-keygen")
                    .args(["-p", "-q", "-m", "PEM", "-P", "test", "-N", "", "-f"])
                    .arg(&path)
                    .output()
                    .unwrap();
                assert!(output.status.success());
                assert_eq!(prepare("", &fs::read(&path).unwrap(), b"").unwrap().0, info);
                let output = Command::new("openssl")
                    .args(["pkcs8", "-topk8", "-passout", "pass:fixture", "-in"])
                    .arg(&path)
                    .output()
                    .unwrap();
                assert!(output.status.success());
                assert!(matches!(
                    prepare("", &output.stdout, b""),
                    Err(Failure::Encrypted)
                ));
                assert!(matches!(
                    prepare("", &output.stdout, b"wrong"),
                    Err(Failure::WrongPassphrase)
                ));
                assert_eq!(prepare("", &output.stdout, b"fixture").unwrap().0, info);
            }
        }
    }
}
