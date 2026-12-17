// NovaScale for Android
// Copyright (C) 2026 NovaScale contributors
//
// SPDX-License-Identifier: Apache-2.0

mod desktop;
mod herdr;
mod herdr_budget;
mod herdr_core;
mod herdr_transport;
mod model;
mod program_status;
mod session;
mod sftp;
mod shell_health;
mod shell_herdr;
mod shell_sessions;
mod ssh_keys;
mod ssh_security;
mod terminal;
mod terminal_metadata;
mod terminal_search;

use jni::objects::{JByteArray, JClass, JString};
use jni::sys::{JNI_FALSE, JNI_TRUE, jboolean, jint, jlong};
use jni::{Env, NativeMethod, jni_sig, jni_str, native_method};
use model::{API_VERSION, Command};
use session::{SessionKind, manager, start_response};
use std::os::fd::{FromRawFd, OwnedFd};
use zeroize::Zeroizing;

const _NATIVE_BUILD_INFO: NativeMethod = native_method! {
    java_type = "cc.galaxnet.novascale.nativecore.NativeCore",
    static extern fn native_build_info() -> JString,
};

const _NATIVE_START_SSH: NativeMethod = native_method! {
    java_type = "cc.galaxnet.novascale.nativecore.NativeCore",
    static extern fn native_start_ssh(fd: jint, request: JString) -> JString,
};

const _NATIVE_START_MANAGED: NativeMethod = native_method! {
    java_type = "cc.galaxnet.novascale.nativecore.NativeCore",
    static extern fn native_start_managed(fd: jint, kind: JString, request: JString, private_key: [jbyte]) -> JString,
};

const _NATIVE_SSH_KEY: NativeMethod = native_method! {
    java_type = "cc.galaxnet.novascale.nativecore.NativeCore",
    static extern fn native_ssh_key(algorithm: JString, input: [jbyte], passphrase: [jbyte]) -> [jbyte],
};

const _NATIVE_PROBE_SHELL: NativeMethod = native_method! {
    java_type = "cc.galaxnet.novascale.nativecore.NativeCore",
    static extern fn native_probe_shell(session_id: jlong, sequence: jlong) -> jint,
};

const _NATIVE_CANCEL_SHELL_PROBE: NativeMethod = native_method! {
    java_type = "cc.galaxnet.novascale.nativecore.NativeCore",
    static extern fn native_cancel_shell_probe(session_id: jlong, sequence: jlong),
};

const _NATIVE_START_HERDR: NativeMethod = native_method! {
    java_type = "cc.galaxnet.novascale.nativecore.NativeCore",
    static extern fn native_start_herdr(fd: jint, request: JString) -> JString,
};

const _NATIVE_START_SFTP: NativeMethod = native_method! {
    java_type = "cc.galaxnet.novascale.nativecore.NativeCore",
    static extern fn native_start_sftp(fd: jint, request: JString) -> JString,
};

const _NATIVE_POLL_EVENT: NativeMethod = native_method! {
    java_type = "cc.galaxnet.novascale.nativecore.NativeCore",
    static extern fn native_poll_event(session_id: jlong, timeout_ms: jint) -> JString,
};

const _NATIVE_SEND_COMMAND: NativeMethod = native_method! {
    java_type = "cc.galaxnet.novascale.nativecore.NativeCore",
    static extern fn native_send_command(session_id: jlong, command: JString) -> jboolean,
};

const _NATIVE_HERDR_CORE_UPLOAD: NativeMethod = native_method! {
    java_type = "cc.galaxnet.novascale.nativecore.NativeCore",
    static extern fn native_herdr_core_upload(session_id: jlong, fd: jint, metadata: JString) -> jboolean,
};

const _NATIVE_HERDR_TUI_UPLOAD: NativeMethod = native_method! {
    java_type = "cc.galaxnet.novascale.nativecore.NativeCore",
    static extern fn native_herdr_tui_upload(session_id: jlong, fd: jint) -> jboolean,
};

const _NATIVE_SNAPSHOT: NativeMethod = native_method! {
    java_type = "cc.galaxnet.novascale.nativecore.NativeCore",
    static extern fn native_snapshot(session_id: jlong) -> [jbyte],
};
const _NATIVE_SNAPSHOT_IMAGES: NativeMethod = native_method! {
    java_type = "cc.galaxnet.novascale.nativecore.NativeCore",
    static extern fn native_snapshot_with_images(session_id: jlong, image_revision: jlong) -> [jbyte],
};
const _NATIVE_HERDR_SNAPSHOT: NativeMethod = native_method! {
    java_type = "cc.galaxnet.novascale.nativecore.NativeCore",
    static extern fn native_herdr_snapshot_with_epoch(session_id: jlong, image_revision: jlong) -> [jbyte],
};
const _NATIVE_FRAME: NativeMethod = native_method! {
    java_type = "cc.galaxnet.novascale.nativecore.NativeCore",
    static extern fn native_frame(session_id: jlong, frame_revision: jlong, image_revision: jlong) -> [jbyte],
};
const _NATIVE_HERDR_FRAME: NativeMethod = native_method! {
    java_type = "cc.galaxnet.novascale.nativecore.NativeCore",
    static extern fn native_herdr_frame_with_epoch(session_id: jlong, frame_revision: jlong, image_revision: jlong) -> [jbyte],
};
const _NATIVE_TERMINAL_SEARCH: NativeMethod = native_method! {
    java_type = "cc.galaxnet.novascale.nativecore.NativeCore",
    static extern fn native_terminal_search(session_id: jlong, epoch: jlong, owner: jlong, query: JString, direction: jint) -> [jbyte],
};
const _NATIVE_GRAPHICS_PROBE: NativeMethod = native_method! {
    java_type = "cc.galaxnet.novascale.nativecore.NativeCore",
    static extern fn native_terminal_graphics_probe(commands: JString, scroll: jint) -> [jbyte],
};

const _NATIVE_TERMINAL_PROBE: NativeMethod = native_method! {
    java_type = "cc.galaxnet.novascale.nativecore.NativeCore",
    static extern fn native_terminal_probe() -> [jbyte],
};

const _NATIVE_RELEASE: NativeMethod = native_method! {
    java_type = "cc.galaxnet.novascale.nativecore.NativeCore",
    static extern fn native_release(session_id: jlong),
};

const _NATIVE_REQUEST_CLOSE: NativeMethod = native_method! {
    java_type = "cc.galaxnet.novascale.nativecore.NativeCore",
    static extern fn native_request_close(session_id: jlong),
};

fn native_build_info<'local>(
    env: &mut Env<'local>,
    _class: JClass<'local>,
) -> Result<JString<'local>, jni::errors::Error> {
    JString::from_str(
        env,
        format!(
            r#"{{"apiVersion":{},"rustCore":"0.1.0","russh":"0.66.2","sshKeyApi":1,"sshSecurityApi":1,"russhSftp":"2.3.0","ghostty":"vt-1.1.0","ghosttyCommit":"58deb5fb92503433c9da25047f9e7932b0ef1a2c","snapshotAbi":2,"imageSnapshotAbi":1,"crypto":"ring+rsa"}}"#,
            API_VERSION
        ),
    )
}

fn native_ssh_key<'local>(
    env: &mut Env<'local>,
    _class: JClass<'local>,
    algorithm: JString<'local>,
    input: JByteArray<'local>,
    passphrase: JByteArray<'local>,
) -> Result<JByteArray<'local>, jni::errors::Error> {
    if java_string_too_long(env, &algorithm, 64)?
        || input.len(env)? > ssh_keys::MAX_KEY_BYTES
        || passphrase.len(env)? > ssh_keys::MAX_PASSPHRASE_BYTES
    {
        return env.byte_array_from_slice(&ssh_keys::size_error());
    }
    let algorithm = algorithm.try_to_string(env)?;
    let input = Zeroizing::new(env.convert_byte_array(input)?);
    let passphrase = Zeroizing::new(env.convert_byte_array(passphrase)?);
    env.byte_array_from_slice(&ssh_keys::packet(&algorithm, &input, &passphrase))
}

fn native_start_managed<'local>(
    env: &mut Env<'local>,
    _class: JClass<'local>,
    fd: jint,
    kind: JString<'local>,
    request: JString<'local>,
    private_key: JByteArray<'local>,
) -> Result<JString<'local>, jni::errors::Error> {
    let invalid = || start_response(Err(session::StartError::InvalidRequest));
    if fd < 0 {
        return JString::from_str(env, invalid());
    }
    // Kotlin has detached the descriptor. Adopt before any fallible JNI call.
    let fd = unsafe { OwnedFd::from_raw_fd(fd) };
    if java_string_too_long(env, &kind, 8)?
        || java_string_too_long(env, &request, session::HERDR_START_JSON_LIMIT)?
        || !(1..=ssh_keys::MAX_KEY_BYTES).contains(&private_key.len(env)?)
    {
        return JString::from_str(env, invalid());
    }
    let kind = match kind.try_to_string(env)?.as_str() {
        "ssh" => SessionKind::Shell,
        "sftp" => SessionKind::Sftp,
        "herdr" => SessionKind::Herdr,
        _ => return JString::from_str(env, invalid()),
    };
    let request = Zeroizing::new(request.try_to_string(env)?);
    if request.len() > session::HERDR_START_JSON_LIMIT {
        return JString::from_str(env, invalid());
    }
    let key = Zeroizing::new(env.convert_byte_array(private_key)?);
    let result = manager().start_with_key(fd, &request, kind, Some(key));
    let id = result.as_ref().ok().copied();
    let response = JString::from_str(env, start_response(result));
    if response.is_err()
        && let Some(id) = id
    {
        manager().release(id);
    }
    response
}

fn native_start_ssh<'local>(
    env: &mut Env<'local>,
    _class: JClass<'local>,
    fd: jint,
    request: JString<'local>,
) -> Result<JString<'local>, jni::errors::Error> {
    start_native(env, fd, request, SessionKind::Shell)
}

fn native_start_herdr<'local>(
    env: &mut Env<'local>,
    _class: JClass<'local>,
    fd: jint,
    request: JString<'local>,
) -> Result<JString<'local>, jni::errors::Error> {
    start_native(env, fd, request, SessionKind::Herdr)
}

fn native_start_sftp<'local>(
    env: &mut Env<'local>,
    _class: JClass<'local>,
    fd: jint,
    request: JString<'local>,
) -> Result<JString<'local>, jni::errors::Error> {
    start_native(env, fd, request, SessionKind::Sftp)
}

fn start_native<'local>(
    env: &mut Env<'local>,
    fd: jint,
    request: JString<'local>,
    kind: SessionKind,
) -> Result<JString<'local>, jni::errors::Error> {
    if fd < 0 {
        return JString::from_str(
            env,
            start_response(Err(session::StartError::InvalidRequest)),
        );
    }
    // Adopt before any JNI string operation so exceptions cannot leak the
    // descriptor transferred by Kotlin.
    let owned = unsafe { OwnedFd::from_raw_fd(fd) };
    if matches!(kind, SessionKind::Herdr)
        && java_string_too_long(env, &request, session::HERDR_START_JSON_LIMIT)?
    {
        return JString::from_str(
            env,
            start_response(Err(session::StartError::InvalidRequest)),
        );
    }
    let request = Zeroizing::new(request.try_to_string(env)?);
    if matches!(kind, SessionKind::Herdr) && request.len() > session::HERDR_START_JSON_LIMIT {
        return JString::from_str(
            env,
            start_response(Err(session::StartError::InvalidRequest)),
        );
    }
    let response = start_response(manager().start(owned, &request, kind));
    JString::from_str(env, response)
}

// Check UTF-16 code units before allocating the Rust String; the subsequent
// byte-length check catches non-ASCII expansion.
fn java_string_too_long(
    env: &mut Env<'_>,
    value: &JString<'_>,
    max: usize,
) -> Result<bool, jni::errors::Error> {
    let length = env
        .call_method(value, jni_str!("length"), jni_sig!("()I"), &[])?
        .i()?;
    Ok(length < 0 || length as usize > max)
}

fn native_poll_event<'local>(
    env: &mut Env<'local>,
    _class: JClass<'local>,
    session_id: jlong,
    timeout_ms: jint,
) -> Result<JString<'local>, jni::errors::Error> {
    let event = manager()
        .get(session_id.max(0) as u64)
        .map(|entry| entry.poll_event(timeout_ms.max(0) as u64))
        .unwrap_or_default();
    JString::from_str(env, event)
}

fn native_probe_shell<'local>(
    _env: &mut Env<'local>,
    _class: JClass<'local>,
    session_id: jlong,
    sequence: jlong,
) -> Result<jint, jni::errors::Error> {
    let status = manager()
        .get(session_id.max(0) as u64)
        .and_then(|entry| entry.probe_shell(sequence.max(0) as u64));
    Ok(match status {
        Some(true) => 1,
        Some(false) => -1,
        None => 0,
    })
}

fn native_cancel_shell_probe<'local>(
    _env: &mut Env<'local>,
    _class: JClass<'local>,
    session_id: jlong,
    sequence: jlong,
) -> Result<(), jni::errors::Error> {
    if let Some(entry) = manager().get(session_id.max(0) as u64) {
        entry.shell_health.cancel(sequence.max(0) as u64);
    }
    Ok(())
}

fn native_send_command<'local>(
    env: &mut Env<'local>,
    _class: JClass<'local>,
    session_id: jlong,
    command: JString<'local>,
) -> Result<jboolean, jni::errors::Error> {
    let Some(entry) = manager().get(session_id.max(0) as u64) else {
        // A rejected SFTP transfer command may still carry a detached file
        // descriptor. Preserve the ordinary path's ownership contract even
        // if the session disappeared before this call reached Rust.
        let command = command.try_to_string(env)?;
        let _ = serde_json::from_str::<Command>(&command);
        return Ok(JNI_FALSE);
    };
    let sent = if entry.is_herdr() {
        let Some(_guard) = entry.begin_herdr_command() else {
            return Ok(JNI_FALSE);
        };
        if java_string_too_long(env, &command, session::HERDR_COMMAND_JSON_LIMIT)? {
            return Ok(JNI_FALSE);
        }
        let command = command.try_to_string(env)?;
        entry.send_herdr_json(&command)
    } else {
        let command = command.try_to_string(env)?;
        serde_json::from_str::<Command>(&command)
            .ok()
            .is_some_and(|command| entry.send_command(command))
    };
    Ok(if sent { JNI_TRUE } else { JNI_FALSE })
}

fn native_herdr_core_upload<'local>(
    env: &mut Env<'local>,
    _class: JClass<'local>,
    session_id: jlong,
    fd: jint,
    metadata: JString<'local>,
) -> Result<jboolean, jni::errors::Error> {
    if fd < 0 {
        return Ok(JNI_FALSE);
    }
    // Kotlin transfers a detached, staged file exactly once. Adopt it before
    // any operation that may reject the request, including JNI conversion.
    let fd = unsafe { OwnedFd::from_raw_fd(fd) };
    let Some(entry) = manager().get(session_id.max(0) as u64) else {
        return Ok(JNI_FALSE);
    };
    if java_string_too_long(env, &metadata, herdr_core::Upload::METADATA_LIMIT)? {
        return Ok(JNI_FALSE);
    }
    Ok(
        if entry.send_herdr_upload(&metadata.try_to_string(env)?, fd) {
            JNI_TRUE
        } else {
            JNI_FALSE
        },
    )
}

fn native_herdr_tui_upload<'local>(
    _env: &mut Env<'local>,
    _class: JClass<'local>,
    session_id: jlong,
    fd: jint,
) -> Result<jboolean, jni::errors::Error> {
    if fd < 0 {
        return Ok(JNI_FALSE);
    }
    // Own the staged file even for a missing or cancelled SFTP session.
    let fd = unsafe { OwnedFd::from_raw_fd(fd) };
    let sent = manager()
        .get(session_id.max(0) as u64)
        .is_some_and(|entry| entry.send_tui_upload(fd));
    Ok(if sent { JNI_TRUE } else { JNI_FALSE })
}

fn native_terminal_search<'local>(
    env: &mut Env<'local>,
    _class: JClass<'local>,
    session_id: jlong,
    epoch: jlong,
    owner: jlong,
    query: JString<'local>,
    direction: jint,
) -> Result<JByteArray<'local>, jni::errors::Error> {
    if session_id <= 0
        || epoch < 0
        || owner <= 0
        || java_string_too_long(env, &query, terminal_search::MAX_QUERY_BYTES)?
    {
        return JByteArray::new(env, 0);
    }
    let Some(entry) = manager().get(session_id as u64) else {
        return JByteArray::new(env, 0);
    };
    let packet = entry.find_text(
        epoch as u64,
        owner as u64,
        &query.try_to_string(env)?,
        direction,
    );
    let output = JByteArray::new(env, packet.len())?;
    let bytes = unsafe { std::slice::from_raw_parts(packet.as_ptr().cast::<i8>(), packet.len()) };
    output.set_region(env, 0, bytes)?;
    Ok(output)
}

fn native_snapshot<'local>(
    env: &mut Env<'local>,
    _class: JClass<'local>,
    session_id: jlong,
) -> Result<JByteArray<'local>, jni::errors::Error> {
    snapshot_for_revision(env, session_id, 0, 0)
}

fn native_snapshot_with_images<'local>(
    env: &mut Env<'local>,
    _class: JClass<'local>,
    session_id: jlong,
    image_revision: jlong,
) -> Result<JByteArray<'local>, jni::errors::Error> {
    snapshot_for_revision(env, session_id, 0, image_revision.max(0) as u64)
}

fn native_frame<'local>(
    env: &mut Env<'local>,
    _class: JClass<'local>,
    session_id: jlong,
    frame_revision: jlong,
    image_revision: jlong,
) -> Result<JByteArray<'local>, jni::errors::Error> {
    snapshot_for_revision(
        env,
        session_id,
        frame_revision.max(0) as u64,
        image_revision.max(0) as u64,
    )
}

fn snapshot_for_revision<'local>(
    env: &mut Env<'local>,
    session_id: jlong,
    frame_revision: u64,
    image_revision: u64,
) -> Result<JByteArray<'local>, jni::errors::Error> {
    let snapshot = manager()
        .get(session_id.max(0) as u64)
        .map(|entry| entry.frame_bytes(frame_revision, image_revision))
        .unwrap_or_default();
    let output = JByteArray::new(env, snapshot.len())?;
    let signed =
        unsafe { std::slice::from_raw_parts(snapshot.as_ptr().cast::<i8>(), snapshot.len()) };
    output.set_region(env, 0, signed)?;
    Ok(output)
}

fn native_herdr_snapshot_with_epoch<'local>(
    env: &mut Env<'local>,
    _class: JClass<'local>,
    session_id: jlong,
    image_revision: jlong,
) -> Result<JByteArray<'local>, jni::errors::Error> {
    native_herdr_frame_with_epoch(env, _class, session_id, 0, image_revision)
}

fn native_herdr_frame_with_epoch<'local>(
    env: &mut Env<'local>,
    _class: JClass<'local>,
    session_id: jlong,
    frame_revision: jlong,
    image_revision: jlong,
) -> Result<JByteArray<'local>, jni::errors::Error> {
    let Some(entry) = manager().get(session_id.max(0) as u64) else {
        return JByteArray::new(env, 0);
    };
    let Some(_guard) = entry.begin_herdr_snapshot() else {
        return JByteArray::new(env, 0);
    };
    // Hold the guard through creation and filling of the Java byte array, so
    // overlapping JNI calls cannot multiply the native snapshot copies.
    let snapshot =
        entry.herdr_frame_bytes(frame_revision.max(0) as u64, image_revision.max(0) as u64);
    let output = JByteArray::new(env, snapshot.len())?;
    let signed =
        unsafe { std::slice::from_raw_parts(snapshot.as_ptr().cast::<i8>(), snapshot.len()) };
    output.set_region(env, 0, signed)?;
    Ok(output)
}

/// Compare visible content, excluding opaque row identities and frame revisions.
#[cfg(feature = "ghostty")]
fn comparable_frame(mut bytes: Vec<u8>) -> Vec<u8> {
    if bytes.len() >= 80 && bytes[..4] == 0x4654564eu32.to_le_bytes() {
        let rows = u32::from_le_bytes(bytes[28..32].try_into().unwrap()) as usize;
        if 80 + rows * 24 <= bytes.len() {
            bytes[8..24].fill(0);
            bytes[80..80 + rows * 24].fill(0);
        }
    }
    bytes
}

#[cfg(feature = "ghostty")]
fn frame_first_text(bytes: &[u8]) -> Option<&[u8]> {
    if bytes.len() < 80 {
        return None;
    }
    let rows = u32::from_le_bytes(bytes[28..32].try_into().ok()?) as usize;
    let cell = 80usize.checked_add(rows.checked_mul(24)?)?.checked_add(8)?;
    let len = u32::from_le_bytes(bytes.get(cell + 16..cell + 20)?.try_into().ok()?) as usize;
    bytes.get(cell + 20..cell + 20 + len)
}

/// Exercises behavior affected by the libghostty-vt 1.0 migration in the
/// packaged library, including replies split across transport reads.
#[cfg(feature = "ghostty")]
fn terminal_vt_release_probe() -> bool {
    // The SIMD path handles large reads while short fragments take different
    // decoder branches. Their complete screen, cursor and replies must agree,
    // including sequences split across vector and UTF-8 boundaries.
    let mut input = b"ASCII ".repeat(24);
    input.extend_from_slice("\r\n界e\u{301}👩\u{200d}💻 mixed text\r\n".as_bytes());
    input.extend_from_slice(b"invalid: \xff\xc0\xaf\xed\xa0\x80\xf4\x90\x80\x80\r\n");
    input.extend_from_slice(b"\x1b[31mred\x1b[0m\r\n\x1b]10;?\x1b\\\x1b[6n");
    let mut complete = terminal::TerminalState::new(80, 24, None);
    complete.feed(&input);
    let expected = comparable_frame(complete.snapshot_bytes());
    let replies = complete.drain_pty_writes();
    if expected.is_empty() {
        return false;
    }
    for size in [1, 7, 15, 16, 17, 31, 32, 33, 63, 64, 65, 255] {
        let mut fragmented = terminal::TerminalState::new(80, 24, None);
        for chunk in input.chunks(size) {
            fragmented.feed(chunk);
        }
        if comparable_frame(fragmented.snapshot_bytes()) != expected
            || fragmented.drain_pty_writes() != replies
        {
            return false;
        }
    }
    let theme = model::TerminalThemeConfig {
        foreground: 0x123456,
        background: 0x234567,
        cursor: 0x345678,
        ansi: vec![0; 16],
    };
    let mut terminal = terminal::TerminalState::new(80, 24, Some(&theme));
    terminal.feed(b"\x1b]10;");
    terminal.feed(b"?\x1b\\");
    if terminal.drain_pty_writes() != b"\x1b]10;rgb:1212/3434/5656\x1b\\" {
        return false;
    }
    // A color set and query in one read must see the updated color and must
    // produce exactly one reply (the old adapter also scanned these queries).
    terminal.feed(b"\x1b]10;#abcdef\x07\x1b]10;?\x07\x1b]11;?\x1b\\\x1b]12;?\x1b\\");
    if terminal.drain_pty_writes()
        != b"\x1b]10;rgb:abab/cdcd/efef\x07\x1b]11;rgb:2323/4545/6767\x1b\\\x1b]12;rgb:3434/5656/7878\x1b\\"
    {
        return false;
    }
    terminal.feed(b"\x1b]110\x07\x1b]10;?\x1b\\");
    if terminal.drain_pty_writes() != b"\x1b]10;rgb:1212/3434/5656\x1b\\" {
        return false;
    }
    terminal.resize_with_metrics(80, 24, 9, 18);
    terminal.feed(b"\x1b[16t");
    if terminal.drain_pty_writes() != b"\x1b[6;18;9t" {
        return false;
    }
    // More than 10 KB of history: the new upstream byte-limit default must
    // not truncate our configured 10,000-line SSH scrollback.
    terminal.feed(b"HISTORY_START\r\n");
    terminal.feed(&b"retained history line\r\n".repeat(300));
    terminal.feed(b"END");
    terminal.scroll(-10_000);
    let top = terminal.snapshot_bytes();
    if frame_first_text(&top) != Some(b"H".as_slice())
        || terminal.scroll_to_bottom().is_none()
        || terminal.scroll_to_bottom().is_some()
    {
        return false;
    }
    // Herdr already keeps history on the host: its local terminal stays at
    // zero scrollback even with the new independent byte and line limits.
    let Some(mut herdr) = terminal::TerminalState::try_new_herdr(80, 24, None) else {
        return false;
    };
    herdr.feed(b"\x1b]10;?\x1b\\\x1b]11;?\x1b\\\x1b]12;?\x1b\\");
    if herdr.drain_pty_writes()
        != b"\x1b]10;rgb:f2f2/f2f2/f2f2\x1b\\\x1b]11;rgb:0000/0000/0000\x1b\\\x1b]12;rgb:f2f2/f2f2/f2f2\x1b\\"
    {
        return false;
    }
    herdr.feed(&b"host-owned history\r\n".repeat(100));
    let active = herdr.snapshot_bytes();
    herdr.scroll(-10_000);
    comparable_frame(active) == comparable_frame(herdr.snapshot_bytes())
}

fn native_terminal_probe<'local>(
    env: &mut Env<'local>,
    _class: JClass<'local>,
) -> Result<JByteArray<'local>, jni::errors::Error> {
    #[cfg(feature = "ghostty")]
    if !terminal_vt_release_probe() {
        return JByteArray::new(env, 0);
    }
    let mut terminal = terminal::TerminalState::new(12, 2, None);
    // Exercise Ghostty's mode parser and packed input-mode ABI in the device probe.
    #[cfg(feature = "ghostty")]
    {
        for (input, expected) in [
            (b"\x1b[?1002;1006h".as_slice(), 4 | 16),
            (b"\x1b[?1002;1006l".as_slice(), 0),
            (b"\x1b[?1003;1006h".as_slice(), 8 | 16),
            (b"\x1b[?2004h".as_slice(), 8 | 16 | 256),
            (b"\x1b[>1u".as_slice(), 8 | 16 | 256 | (1 << 9)),
            (b"\x1b[>9u".as_slice(), 8 | 16 | 256 | (9 << 9)),
            (b"\x1b[<u".as_slice(), 8 | 16 | 256 | (1 << 9)),
            (b"\x1b[?1049h".as_slice(), 8 | 16 | 256),
            (b"\x1b[?1049l".as_slice(), 8 | 16 | 256 | (1 << 9)),
            (b"\x1bc".as_slice(), 0),
            (b"\x1b[>4;2m".as_slice(), 1 << 15),
            (b"\x1b[?1h".as_slice(), (1 << 15) | (1 << 16)),
            (b"\x1b[>4m".as_slice(), 1 << 16),
            (b"\x1b[?1l".as_slice(), 0),
        ] {
            terminal.feed(input);
            let snapshot = terminal.snapshot_bytes();
            if snapshot.len() < 80
                || i32::from_le_bytes(snapshot[56..60].try_into().unwrap()) != expected
            {
                return JByteArray::new(env, 0);
            }
        }
    }
    #[cfg(feature = "ghostty")]
    {
        terminal.feed(b"\x1b]52;c;Y2xpcGJv");
        terminal.feed(b"YXJk\x07");
        if terminal.take_clipboard().as_deref() != Some("clipboard")
            || terminal.take_clipboard().is_some()
        {
            return JByteArray::new(env, 0);
        }
        terminal.feed(b"\x1b]52;c;?\x1b\\");
        if terminal.take_clipboard().is_some() || !terminal.drain_pty_writes().is_empty() {
            return JByteArray::new(env, 0);
        }
        terminal.feed(b"\x1b]52;c;%%%\x07");
        if terminal.take_clipboard().is_some() {
            return JByteArray::new(env, 0);
        }
    }
    #[cfg(feature = "ghostty")]
    terminal.feed(b"\x1b]8;;https://fixture.invalid/docs\x07");
    terminal.feed(b"\x1b[1;32mGhostty\x1b[0m");
    #[cfg(feature = "ghostty")]
    terminal.feed(b"\x1b]8;;\x1b\\");
    let snapshot = terminal.snapshot_bytes();
    #[cfg(feature = "ghostty")]
    {
        let offset = u32::from_le_bytes(snapshot[64..68].try_into().unwrap()) as usize;
        let revision = u64::from_le_bytes(snapshot[offset + 8..offset + 16].try_into().unwrap());
        let lean = terminal.snapshot_bytes_since(revision);
        if lean.len() < offset + 24 || lean[offset + 16..offset + 20] != [0; 4] {
            return JByteArray::new(env, 0);
        }
    }
    let output = JByteArray::new(env, snapshot.len())?;
    let signed =
        unsafe { std::slice::from_raw_parts(snapshot.as_ptr().cast::<i8>(), snapshot.len()) };
    output.set_region(env, 0, signed)?;
    Ok(output)
}

fn native_release<'local>(
    _env: &mut Env<'local>,
    _class: JClass<'local>,
    session_id: jlong,
) -> Result<(), jni::errors::Error> {
    manager().release(session_id.max(0) as u64);
    Ok(())
}

fn native_request_close<'local>(
    _env: &mut Env<'local>,
    _class: JClass<'local>,
    session_id: jlong,
) -> Result<(), jni::errors::Error> {
    // Signal only: no SSH I/O, task join or terminal destruction on the caller.
    if let Some(entry) = manager().get(session_id.max(0) as u64) {
        entry.close();
    }
    Ok(())
}

fn native_terminal_graphics_probe<'local>(
    env: &mut Env<'local>,
    _class: JClass<'local>,
    commands: JString,
    scroll: jint,
) -> Result<JByteArray<'local>, jni::errors::Error> {
    use base64::Engine;
    let encoded = commands.try_to_string(env)?;
    let data = base64::engine::general_purpose::STANDARD
        .decode(encoded)
        .unwrap_or_default();
    let mut terminal = terminal::TerminalState::new(80, 24, None);
    terminal.resize_with_metrics(80, 24, 8, 16);
    for chunk in data.chunks(17) {
        terminal.feed(chunk);
    }
    terminal.scroll(scroll.clamp(-100, 100));
    let snapshot = terminal.snapshot_bytes();
    #[cfg(feature = "ghostty")]
    {
        let offset = u32::from_le_bytes(snapshot[64..68].try_into().unwrap()) as usize;
        let revision = u64::from_le_bytes(snapshot[offset + 8..offset + 16].try_into().unwrap());
        let lean = terminal.snapshot_bytes_since(revision);
        if lean.len() < offset + 24 || lean[offset + 16..offset + 20] != [0; 4] {
            return JByteArray::new(env, 0);
        }
    }
    let output = JByteArray::new(env, snapshot.len())?;
    let signed =
        unsafe { std::slice::from_raw_parts(snapshot.as_ptr().cast::<i8>(), snapshot.len()) };
    output.set_region(env, 0, signed)?;
    Ok(output)
}
