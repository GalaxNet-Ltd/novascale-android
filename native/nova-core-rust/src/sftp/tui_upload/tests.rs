// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0

use super::*;
use russh_sftp::{
    protocol::{Attrs, Handle, Status, StatusCode},
    server,
};
use std::{io::Write, os::unix::net::UnixStream, sync::Mutex};

const NAME: &str = "报告 'sample' $(test).txt";

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Case {
    Success,
    DirectoryExists,
    PublicDirectory,
    FileExists,
    PublicFile,
    CancelOpen,
    CancelWrite,
    WriteFailure,
    CloseFailure,
    WrongSize,
    Symlink,
    RemoveFailure,
}

#[derive(Default, Debug)]
struct Trace {
    directory: String,
    path: String,
    data: Vec<u8>,
    closed: bool,
    checked_after_close: bool,
    removed: bool,
    rmdir: bool,
}

struct Fixture {
    case: Case,
    trace: Arc<Mutex<Trace>>,
    cancel: CancellationToken,
}

fn ok(id: u32) -> Result<Status, StatusCode> {
    Ok(Status {
        id,
        status_code: StatusCode::Ok,
        error_message: String::new(),
        language_tag: String::new(),
    })
}

impl server::Handler for Fixture {
    type Error = StatusCode;

    fn unimplemented(&self) -> Self::Error {
        StatusCode::OpUnsupported
    }

    async fn mkdir(
        &mut self,
        id: u32,
        path: String,
        attrs: FileAttributes,
    ) -> Result<Status, StatusCode> {
        assert_eq!(attrs.permissions, Some(0o700));
        assert_eq!(attrs.uid, None);
        let nonce = path.strip_prefix("/tmp/novascale-").unwrap();
        assert_eq!(nonce.len(), 32);
        assert!(
            nonce
                .bytes()
                .all(|c| c.is_ascii_hexdigit() && !c.is_ascii_uppercase())
        );
        self.trace.lock().unwrap().directory = path;
        if self.case == Case::DirectoryExists {
            return Err(StatusCode::Failure);
        }
        ok(id)
    }

    async fn lstat(&mut self, id: u32, path: String) -> Result<Attrs, StatusCode> {
        let mut log = self.trace.lock().unwrap();
        let attrs = if path == log.directory {
            mode(if self.case == Case::PublicDirectory {
                0o040755
            } else {
                0o040700
            })
        } else {
            assert_eq!(path, log.path);
            log.checked_after_close = log.closed;
            let mut attrs = mode(if self.case == Case::Symlink {
                0o120600
            } else {
                0o100600
            });
            attrs.size = Some(log.data.len() as u64 + u64::from(self.case == Case::WrongSize));
            attrs
        };
        Ok(Attrs { id, attrs })
    }

    async fn open(
        &mut self,
        id: u32,
        name: String,
        flags: OpenFlags,
        attrs: FileAttributes,
    ) -> Result<Handle, StatusCode> {
        let mut log = self.trace.lock().unwrap();
        assert_eq!(name, format!("{}/{NAME}", log.directory));
        assert_eq!(
            flags.bits(),
            (OpenFlags::CREATE | OpenFlags::EXCLUDE | OpenFlags::WRITE).bits()
        );
        assert_eq!(attrs.permissions, Some(0o600));
        assert_eq!(attrs.uid, None);
        log.path = name;
        if self.case == Case::FileExists {
            return Err(StatusCode::Failure);
        }
        if self.case == Case::CancelOpen {
            self.cancel.cancel();
        }
        Ok(Handle {
            id,
            handle: "h".into(),
        })
    }

    async fn fstat(&mut self, id: u32, handle: String) -> Result<Attrs, StatusCode> {
        assert_eq!(handle, "h");
        let mut attrs = mode(if self.case == Case::PublicFile {
            0o100644
        } else {
            0o100600
        });
        attrs.size = Some(0);
        Ok(Attrs { id, attrs })
    }

    async fn write(
        &mut self,
        id: u32,
        handle: String,
        offset: u64,
        data: Vec<u8>,
    ) -> Result<Status, StatusCode> {
        assert_eq!(handle, "h");
        assert!(data.len() <= CHUNK);
        let mut log = self.trace.lock().unwrap();
        assert!(!log.closed);
        let end = offset as usize + data.len();
        if end > log.data.len() {
            log.data.resize(end, 0);
        }
        log.data[offset as usize..end].copy_from_slice(&data);
        if self.case == Case::CancelWrite {
            self.cancel.cancel();
        }
        if matches!(self.case, Case::WriteFailure | Case::RemoveFailure) {
            return Err(StatusCode::Failure);
        }
        ok(id)
    }

    async fn close(&mut self, id: u32, handle: String) -> Result<Status, StatusCode> {
        assert_eq!(handle, "h");
        self.trace.lock().unwrap().closed = true;
        if self.case == Case::CloseFailure {
            return Err(StatusCode::Failure);
        }
        ok(id)
    }

    async fn remove(&mut self, id: u32, path: String) -> Result<Status, StatusCode> {
        let mut log = self.trace.lock().unwrap();
        assert_eq!(path, log.path);
        assert!(log.closed);
        log.removed = true;
        if self.case == Case::RemoveFailure {
            return Err(StatusCode::Failure);
        }
        ok(id)
    }

    async fn rmdir(&mut self, id: u32, path: String) -> Result<Status, StatusCode> {
        let mut log = self.trace.lock().unwrap();
        assert_eq!(path, log.directory);
        log.rmdir = true;
        ok(id)
    }
}

fn exercise(case: Case, local: OwnedFd, size: u64) -> (Value, Trace) {
    crate::session::runtime().unwrap().block_on(async {
        let (cl, srv) = tokio::io::duplex(4096);
        let cancel = CancellationToken::new();
        let trace = Arc::new(Mutex::new(Trace::default()));
        server::run(
            srv,
            Fixture {
                case,
                trace: trace.clone(),
                cancel: cancel.clone(),
            },
        )
        .await;
        let sftp = Arc::new(responses::session(cl));
        sftp.set_timeout(2);
        sftp.init().await.unwrap();
        let upload = HerdrTuiUpload {
            name: NAME.into(),
            size,
        };
        let receipt = upload.transfer(&sftp, local, &cancel).await;
        let log = std::mem::take(&mut *trace.lock().unwrap());
        (receipt, log)
    })
}

fn staged(data: &[u8]) -> OwnedFd {
    let mut file = tempfile::tempfile().unwrap();
    file.write_all(data).unwrap();
    file.into()
}

#[test]
fn private_exclusive_upload_preserves_name_and_verifies_final_size() {
    let data = (0..CHUNK * (MAX_WRITES + 2) + 3)
        .map(|i| (i % 233) as u8)
        .collect::<Vec<_>>();
    let (receipt, log) = exercise(Case::Success, staged(&data), data.len() as u64);
    assert_eq!(
        receipt,
        json!({"ok":true,"bytes":data.len(),"path":log.path})
    );
    assert_eq!(log.data, data);
    assert!(log.checked_after_close && !log.removed && !log.rmdir);
    let (empty, second) = exercise(Case::Success, staged(&[]), 0);
    assert_eq!(empty, json!({"ok":true,"bytes":0,"path":second.path}));
    assert_ne!(log.directory, second.directory);
    assert!(second.checked_after_close && second.data.is_empty());
}

#[test]
fn collisions_permissions_and_cancellation_respect_ownership() {
    for case in [
        Case::DirectoryExists,
        Case::PublicDirectory,
        Case::FileExists,
        Case::PublicFile,
        Case::CancelOpen,
        Case::CancelWrite,
        Case::WriteFailure,
        Case::CloseFailure,
        Case::WrongSize,
        Case::Symlink,
        Case::RemoveFailure,
    ] {
        let (receipt, log) = exercise(case, staged(b"test"), 4);
        assert_eq!(
            receipt,
            json!({"ok":false,"rejected":case != Case::RemoveFailure}),
            "{case:?}"
        );
        let created = !matches!(
            case,
            Case::DirectoryExists | Case::PublicDirectory | Case::FileExists
        );
        assert_eq!(log.removed, created, "{case:?}");
        assert_eq!(log.closed, created, "{case:?}");
        assert_eq!(log.rmdir, case != Case::DirectoryExists, "{case:?}");
        if !created || matches!(case, Case::PublicFile | Case::CancelOpen) {
            assert!(log.data.is_empty(), "{case:?}");
        }
    }
}

#[test]
fn nonregular_or_changed_staging_file_never_touches_remote_data() {
    let (stream, _peer) = UnixStream::pair().unwrap();
    for (local, size) in [(stream.into(), 0), (staged(b"bad"), 2), (staged(b"bad"), 4)] {
        let (receipt, log) = exercise(Case::Success, local, size);
        assert_eq!(receipt, json!({"ok":false,"rejected":true}));
        assert!(log.directory.is_empty());
    }
}

#[test]
fn upload_requires_host_pin_safe_leaf_and_bounded_size() {
    let request = |name: &str, size: u64, pin: Option<&str>| {
        let request: StartRequest = serde_json::from_value(json!({
            "host":"fixture.invalid", "username":"test", "authentication":{"type":"none"},
            "expectedHostKey":pin, "herdrTuiUpload":{"name":name,"size":size}
        }))
        .unwrap();
        request.validate().is_ok()
    };
    let pin = Some("SHA256:fixture");
    assert!(request(NAME, MAX_BYTES, pin));
    assert!(!request(NAME, 0, None));
    assert!(!request(NAME, 0, Some("invalid")));
    assert!(!request(NAME, MAX_BYTES + 1, pin));
    for name in [
        "",
        " ",
        ".",
        "..",
        "/tmp/file",
        "../file",
        "a/b",
        "a\\b",
        "\0",
        "a\n",
        "\u{202e}txt",
        "a\u{2028}b",
        &"中".repeat(86),
    ] {
        assert!(!request(name, 1, pin));
    }
}
