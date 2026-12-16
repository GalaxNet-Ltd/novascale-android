// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0

use super::{API, Event, Failure, MAX_PASSWORD, Session, open, sessions};
use jni::{
    Env, NativeMethod, native_method,
    objects::{JByteArray, JClass, JString},
    sys::{JNI_FALSE, JNI_TRUE, jboolean, jint, jlong},
};
use std::{
    os::fd::{FromRawFd, OwnedFd},
    sync::Arc,
    time::Duration,
};
use zeroize::Zeroizing;

type Result<T> = std::result::Result<T, jni::errors::Error>;

const _OPEN: NativeMethod = native_method! {
    java_type = "cc.galaxnet.novascale.nativecore.DesktopBridge",
    static extern fn native_open(fd: jint, options: JString) -> jlong,
};
const _LOGIN: NativeMethod = native_method! {
    java_type = "cc.galaxnet.novascale.nativecore.DesktopBridge",
    static extern fn native_login(handle: jlong, password: [jbyte]) -> jboolean,
};
const _COMMAND: NativeMethod = native_method! {
    java_type = "cc.galaxnet.novascale.nativecore.DesktopBridge",
    static extern fn native_command(handle: jlong, command: JString) -> jboolean,
};
const _POLL: NativeMethod = native_method! {
    java_type = "cc.galaxnet.novascale.nativecore.DesktopBridge",
    static extern fn native_poll(handle: jlong, timeout_ms: jint) -> [jbyte],
};
const _LATENCY: NativeMethod = native_method! {
    java_type = "cc.galaxnet.novascale.nativecore.DesktopBridge",
    static extern fn native_latency(handle: jlong) -> jint,
};
const _CLOSE: NativeMethod = native_method! {
    java_type = "cc.galaxnet.novascale.nativecore.DesktopBridge",
    static extern fn native_close(handle: jlong),
};

fn get(handle: jlong) -> Option<Arc<Session>> {
    sessions().lock().unwrap().get(&(handle as u64)).cloned()
}

fn native_open<'a>(
    env: &mut Env<'a>,
    _class: JClass<'a>,
    fd: jint,
    options: JString<'a>,
) -> Result<jlong> {
    if fd < 0 {
        return Ok(0);
    }
    // Transfer before JNI conversion or validation. Every early return closes
    // the descriptor, including Java exceptions and failed session admission.
    let fd = unsafe { OwnedFd::from_raw_fd(fd) };
    if crate::java_string_too_long(env, &options, 8192)? {
        return Ok(0);
    }
    let raw = options.try_to_string(env)?;
    Ok(serde_json::from_str(&raw)
        .ok()
        .and_then(|opts| open(fd, opts))
        .unwrap_or(0) as jlong)
}

fn native_login<'a>(
    env: &mut Env<'a>,
    _class: JClass<'a>,
    handle: jlong,
    password: JByteArray<'a>,
) -> Result<jboolean> {
    let Some(session) = get(handle) else {
        return Ok(JNI_FALSE);
    };
    let len = password.len(env)?;
    if len > MAX_PASSWORD {
        return Ok(JNI_FALSE);
    }
    let mut bytes = Zeroizing::new(vec![0_u8; len]);
    // JNI bytes are signed, with the same size, alignment and valid bit
    // patterns. Keep only one native copy, even for non-ASCII passwords.
    let dest = unsafe { std::slice::from_raw_parts_mut(bytes.as_mut_ptr().cast::<i8>(), len) };
    if !dest.is_empty() {
        password.get_region(env, 0, dest)?;
    }
    Ok(if session.login(bytes) {
        JNI_TRUE
    } else {
        JNI_FALSE
    })
}

fn native_command<'a>(
    env: &mut Env<'a>,
    _class: JClass<'a>,
    handle: jlong,
    command: JString<'a>,
) -> Result<jboolean> {
    let Some(session) = get(handle) else {
        return Ok(JNI_FALSE);
    };
    if crate::java_string_too_long(env, &command, 400_000)? {
        return Ok(JNI_FALSE);
    }
    let json = Zeroizing::new(command.try_to_string(env)?);
    let sent = serde_json::from_str(&json).is_ok_and(|request| session.submit(request));
    Ok(if sent { JNI_TRUE } else { JNI_FALSE })
}

fn native_poll<'a>(
    env: &mut Env<'a>,
    _class: JClass<'a>,
    handle: jlong,
    timeout_ms: jint,
) -> Result<JByteArray<'a>> {
    let event = match get(handle) {
        Some(session) => session
            .bus
            .poll(Duration::from_millis(timeout_ms.clamp(0, 2000) as u64)),
        None => Some(Event::Failure(Failure::Closed)),
    };
    let Some(event) = event else {
        return JByteArray::new(env, 0);
    };
    let mut header = vec![API];
    let mut payload = Vec::new();
    match event {
        Event::Challenge => header.push(1),
        Event::Waiting => header.push(2),
        Event::Ready => header.push(3),
        Event::State {
            epoch,
            display,
            displays,
            controllable,
            platform,
        } => {
            header.push(4);
            payload = serde_json::json!({
                "epoch":epoch, "display":display, "displays":displays, "controllable":controllable,
                "platform":platform,
            })
            .to_string()
            .into_bytes();
        }
        Event::Video {
            epoch,
            codec,
            key,
            pts_us,
            bytes,
        } => {
            header.extend_from_slice(&[5, codec as u8, u8::from(key)]);
            header.extend_from_slice(&epoch.to_le_bytes());
            header.extend_from_slice(&pts_us.to_le_bytes());
            payload = bytes;
        }
        Event::Failure(reason) => {
            header.push(6);
            header.extend_from_slice(reason.code().as_bytes());
        }
    }
    let array = JByteArray::new(env, header.len() + payload.len())?;
    for (offset, data) in [(0, header.as_slice()), (header.len(), payload.as_slice())] {
        if !data.is_empty() {
            // No native concatenation or base64 copy of a video access unit.
            let signed =
                unsafe { std::slice::from_raw_parts(data.as_ptr().cast::<i8>(), data.len()) };
            array.set_region(env, offset as jint, signed)?;
        }
    }
    Ok(array)
}

fn native_latency<'a>(_env: &mut Env<'a>, _class: JClass<'a>, handle: jlong) -> Result<jint> {
    Ok(get(handle).map_or(0, |session| session.bus.latency() as jint))
}

fn native_close<'a>(_env: &mut Env<'a>, _class: JClass<'a>, handle: jlong) -> Result<()> {
    let removed = sessions().lock().unwrap().remove(&(handle as u64));
    if let Some(session) = removed {
        session.close();
    }
    Ok(())
}
