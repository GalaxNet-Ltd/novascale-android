// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0

use super::*;
use serde_json::json;
use std::io::{Read, Write};
use std::os::unix::net::UnixStream;
use wire::{Fields, Message};

fn read_packet(reader: &mut impl Read) -> Vec<u8> {
    let mut header = [0u8; 4];
    reader.read_exact(&mut header[..1]).unwrap();
    let extra = (header[0] & 3) as usize;
    reader.read_exact(&mut header[1..1 + extra]).unwrap();
    let len = (u32::from_le_bytes(header) >> 2) as usize;
    assert!(len <= wire::MAX_PACKET);
    let mut bytes = vec![0; len];
    reader.read_exact(&mut bytes).unwrap();
    bytes
}

fn fields(bytes: &[u8], tag: u32) -> Fields<'_> {
    Fields::parse(Fields::parse(bytes).unwrap().data(tag).unwrap()).unwrap()
}

fn request(epoch: u64, mut json: serde_json::Value) -> Request {
    json["api"] = json!(API);
    json["epoch"] = json!(epoch);
    serde_json::from_value(json).unwrap()
}

fn options() -> Options {
    Options {
        api: API,
        peer: "127.0.0.1".into(),
        codecs: vec![Codec::Vp8, Codec::Vp9, Codec::Hevc],
    }
}

#[test]
fn interrupted_frame_reads_retain_header_and_payload_and_cap_at_each_phase() {
    crate::session::runtime().unwrap().block_on(async {
        use tokio::io::{AsyncWriteExt, duplex};
        let mut reader = wire::Reader::default();
        let (mut tx, mut rx) = duplex(128);
        for fragment in [&[1u8][..], &[1, 65, 65][..]] {
            tx.write_all(fragment).await.unwrap();
            tokio::select! {
                biased;
                _ = reader.packet(&mut rx, false) => panic!("incomplete frame"),
                _ = tokio::task::yield_now() => {}
            }
        }
        tx.write_all(&[65; 62]).await.unwrap();
        drop(tx);
        assert_eq!(reader.packet(&mut rx, false).await.unwrap(), vec![65; 64]);
        assert_eq!(reader.packet(&mut rx, false).await, Err(Failure::Closed));

        for len in [0, 1, 63, 64, 16383, 16384, 4194303, 4194304] {
            let data = vec![0xb5; len];
            let mut stream = vec![];
            wire::frame(&mut stream, &data);
            assert_eq!(reader.packet(&mut &stream[..], true).await.unwrap(), data);
        }
        for (authorized, cap) in [(false, 256 * 1024), (true, wire::MAX_PACKET)] {
            let header = (((cap + 1) as u32) << 2 | 3).to_le_bytes();
            let mut reader = wire::Reader::default();
            assert_eq!(
                reader.packet(&mut &header[..], authorized).await,
                Err(Failure::Protocol)
            );
        }
    });
}

#[test]
fn invalid_fields_ambiguous_operations_and_oversized_batches_fail_closed() {
    for invalid in [
        &[0][..],
        &[0x80; 11],
        &[0x08, 0x80],
        &[0x0d, 0],
        &[0x0a, 2, 1],
        &[0x0b],
        &[8, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 0xff, 2],
        &[0x08, 0].repeat(129),
    ] {
        assert!(Fields::parse(invalid).is_err());
    }
    let receive = protocol::receive;
    assert!(matches!(receive(&[0x4a, 0]), Err(Failure::Protocol))); // absent challenge
    assert!(matches!(
        receive(&[0x2a, 0, 0x4a, 0]),
        Err(Failure::Protocol)
    ));
    assert!(matches!(receive(&[0x1a, 0]), Err(Failure::Unsupported)));
    assert!(matches!(
        receive(&[0x82, 1, 0]),
        Ok(protocol::Incoming::Ignore)
    )); // clipboard
    let mut big = Message::default();
    big.message(6, |video| {
        video.message(12, |batch| {
            for _ in 0..65 {
                batch.message(1, |unit| unit.bytes(1, b"frame"));
            }
        })
    });
    assert!(matches!(receive(big.payload()), Err(Failure::Protocol)));
    for (width, origin) in [(0, 0), (128, i32::MAX), (16385, 0)] {
        let mut invalid = Message::default();
        invalid.message(25, |peer| {
            peer.message(4, |display| {
                display.signed(1, origin);
                display.number(3, width);
                display.number(4, 128);
            })
        });
        assert!(matches!(receive(invalid.payload()), Err(Failure::Protocol)));
    }
}

#[test]
fn platform_is_an_allowlisted_hint_and_index_only_switches_retain_geometry() {
    for (value, expected) in [
        ("Mac OS", "macOS"),
        ("macOS", "macOS"),
        ("windows", "Windows"),
        ("Linux", "Linux"),
        ("Android", "Android"),
        ("iOS", "iOS"),
        ("Windows\nother", ""),
        ("\u{202E}Linux", ""),
        ("", ""),
    ] {
        let mut message = Message::default();
        message.message(25, |peer| {
            peer.bytes(3, value.as_bytes());
            peer.message(4, |d| {
                d.number(3, 100);
                d.number(4, 100);
            });
        });
        assert!(matches!(protocol::receive(message.payload()),
            Ok(protocol::Incoming::Displays(_, 0, platform)) if platform == expected));
    }
    let mut index_only = Message::default();
    index_only.message(19, |m| m.message(5, |d| d.number(1, 1)));
    assert!(matches!(
        protocol::receive(index_only.payload()),
        Ok(protocol::Incoming::Switch(1, None))
    ));
    let mut truncated = Message::default();
    truncated.message(19, |m| m.message(5, |d| d.number(4, 1280)));
    assert!(matches!(
        protocol::receive(truncated.payload()),
        Err(Failure::Protocol)
    ));
}

#[test]
fn login_refusal_uses_stable_redacted_errors() {
    for (reason, failure) in [
        ("Wrong Password", Failure::Password),
        ("Empty Password", Failure::Password),
        ("Untrusted host-controlled diagnostic", Failure::Denied),
    ] {
        let mut login = Message::default();
        login.message(8, |response| response.bytes(1, reason.as_bytes()));
        assert!(matches!(protocol::receive(login.payload()), Err(e) if e == failure));
    }
}

#[test]
fn cursor_geometry_wheel_deltas_and_shortcuts() {
    let display = Display {
        x: -1920,
        y: -200,
        width: 1920,
        height: 1080,
        name: "".into(),
    };
    let encode = |json| {
        let cmd = request(1, json);
        assert!(cmd.command.valid());
        let mut payload = vec![];
        protocol::input(&mut payload, &cmd.command, &display);
        payload
    };
    let pointer = encode(
        json!({"type":"pointer","action":"wheel","x":1.0,"y":0.5,"dx":-2,"dy":1,"button":1}),
    );
    let mut cursor = &pointer[..];
    for (mask, x, y) in [(0, -1, 340), (3, -2, 1)] {
        let packet = read_packet(&mut cursor);
        let mouse = fields(&packet, 10);
        assert_eq!(mouse.integer(1), Ok(mask));
        assert_eq!(mouse.signed(2), Ok(x));
        assert_eq!(mouse.signed(3), Ok(y));
    }
    assert!(cursor.is_empty());
    let key = encode(json!({"type":"key","key":"c","modifiers":13}));
    let packet = read_packet(&mut &key[..]);
    let shortcut = fields(&packet, 15);
    assert_eq!(shortcut.bool(2), Ok(true));
    assert_eq!(shortcut.integer(4), Ok(99));
    assert_eq!(shortcut.data(8).unwrap(), [4, 29, 23]);
    let modifier = encode(json!({"type":"key","key":"Ctrl","modifiers":0}));
    let mut cursor = &modifier[..];
    for down in [true, false] {
        let packet = read_packet(&mut cursor);
        let key = fields(&packet, 15);
        assert_eq!(key.bool(1), Ok(down));
        assert_eq!(key.integer(3), Ok(4));
    }
    let ime = encode(json!({"type":"text","text":"你好🌕"}));
    let packet = read_packet(&mut &ime[..]);
    assert_eq!(fields(&packet, 15).data(6), Ok("你好🌕".as_bytes()));
    for invalid in [
        json!({"type":"pointer","action":"move","x":1.01,"y":0.5,"dx":0,"dy":0,"button":1}),
        json!({"type":"key","key":"unknown","modifiers":0}),
        json!({"type":"text","text":"a".repeat(65537)}),
    ] {
        assert!(!request(1, invalid).command.valid());
    }
}

#[test]
fn bounded_delivery_preserves_state_order_and_revokes_frames_on_changes() {
    let bus = Bus::default();
    let state = |epoch| Event::State {
        epoch,
        controllable: true,
        platform: "",
        display: 0,
        displays: vec![],
    };
    let video = || Event::Video {
        epoch: 1,
        codec: Codec::Vp9,
        key: true,
        pts_us: 1,
        bytes: vec![1, 2, 3],
    };
    assert!(bus.publish(state(1)));
    for _ in 0..MAX_FRAMES {
        assert!(bus.publish(video()));
    }
    assert!(!bus.publish(video()));
    assert!(bus.publish(state(1)));
    assert!(matches!(
        bus.poll(Duration::ZERO),
        Some(Event::State { epoch: 1, .. })
    ));
    assert!(bus.publish(state(2)));
    assert!(!bus.publish(video()));
    assert!(matches!(
        bus.poll(Duration::ZERO),
        Some(Event::State { epoch: 2, .. })
    ));
    assert!(bus.poll(Duration::ZERO).is_none());
    let data = bus.current.lock().unwrap();
    assert_eq!((data.frames, data.bytes), (0, 0));
}

struct Link {
    session: Arc<Session>,
    id: u64,
}

impl Drop for Link {
    fn drop(&mut self) {
        sessions().lock().unwrap().remove(&self.id);
        self.session.close();
    }
}

impl Link {
    fn new(fd: impl Into<OwnedFd>) -> Self {
        let id = open(fd.into(), options()).unwrap();
        let session = sessions().lock().unwrap().get(&id).unwrap().clone();
        Link { session, id }
    }

    fn next(&self) -> Event {
        self.session
            .bus
            .poll(Duration::from_secs(3))
            .expect("desktop event")
    }

    fn issue(&self, epoch: u64, json: serde_json::Value) -> bool {
        self.session.submit(request(epoch, json))
    }

    fn present(&self, epoch: u64) -> bool {
        self.issue(epoch, json!({"type":"presented"}))
    }
}

fn send(host: &mut UnixStream, number: u32, msg: impl FnOnce(&mut Message)) {
    let mut output = vec![];
    wire::send(&mut output, number, msg);
    host.write_all(&output).unwrap();
}

fn frame(host: &mut UnixStream, screen: u64, codec: u32, key: bool) {
    send(host, 6, |v| {
        v.number(14, screen);
        v.message(codec, |units| {
            units.message(1, |unit| {
                unit.bytes(1, b"picture");
                unit.number(2, key as u64);
                unit.number(3, 1000);
            })
        });
    });
}

#[test]
fn socket_login_approval_keyframes_permissions_codec_rejection_display_and_cancel() {
    let (client, mut host) = UnixStream::pair().unwrap();
    host.set_read_timeout(Some(Duration::from_secs(3))).unwrap();
    let link = Link::new(client);
    let password = || Zeroizing::new(b"fixture".to_vec());
    assert!(!link.session.login(password()));
    send(&mut host, 9, |hash| {
        hash.bytes(1, b"salt");
        hash.bytes(2, b"nonce");
    });
    assert!(matches!(link.next(), Event::Challenge));
    assert!(link.session.login(password()));
    assert!(!link.session.login(password()));
    let packet = read_packet(&mut host);
    let login = fields(&packet, 7);
    let proof = login
        .data(2)
        .unwrap()
        .iter()
        .map(|v| format!("{v:02x}"))
        .collect::<String>();
    assert_eq!(
        proof,
        "ad72b51059e3daf90b81d7eb304560f257887f210e1dfe1f6c3c99208194c34f"
    );
    let options = Fields::parse(login.data(6).unwrap()).unwrap();
    assert_eq!(
        (options.integer(7), options.integer(8), options.integer(9)),
        (Ok(2), Ok(2), Ok(1))
    );
    assert_eq!(fields(login.data(6).unwrap(), 10).integer(3), Ok(1));
    send(&mut host, 8, |response| {
        response.bytes(1, b"No Password Access")
    });
    assert!(matches!(link.next(), Event::Waiting));
    send(&mut host, 19, |misc| misc.message(6, |_| {}));
    send(&mut host, 8, |response| {
        response.message(2, |peer| {
            peer.bytes(3, b"Mac OS");
            for x in [0, -640] {
                peer.message(4, |d| {
                    d.signed(1, x);
                    d.number(3, 640);
                    d.number(4, 480);
                    d.bytes(5, b"safe\nname");
                });
            }
        })
    });
    assert!(matches!(link.next(), Event::Ready));
    assert!(
        matches!(link.next(), Event::State { epoch:1,display:0,controllable:false,displays,platform:"macOS" }
        if displays.len()==2 && displays[0].name=="safename")
    );
    assert!(!link.present(1));
    send(&mut host, 5, |ping| {
        ping.number(1, 123);
        ping.number(3, 45);
        ping.bytes(9, b"opaque");
    });
    let ping = read_packet(&mut host);
    assert_eq!(fields(&ping, 5).integer(1), Ok(123));
    assert!(fields(&ping, 5).data(9).unwrap().is_empty());
    assert_eq!(link.session.bus.latency(), 45);
    let read_misc =
        |host: &mut UnixStream, tag| assert!(fields(&read_packet(host), 19).bool(tag).unwrap());
    let read_refresh = |host: &mut UnixStream, index| {
        let packet = read_packet(host);
        let misc = fields(&packet, 19);
        assert!(matches!(misc.oneof(&[10, 31]), Ok(Some((31, _)))));
        assert_eq!(misc.integer(31), Ok(index));
    };
    frame(&mut host, 0, 11, false);
    read_refresh(&mut host, 0); // request key
    read_misc(&mut host, 12); // acknowledge packet, including a discarded inter-frame
    frame(&mut host, 0, 11, true);
    read_misc(&mut host, 12);
    assert!(matches!(
        link.next(),
        Event::Video {
            epoch: 1,
            codec: Codec::Hevc,
            key: true,
            ..
        }
    ));
    assert!(link.present(1));
    assert!(!link.issue(1, json!({"type":"key","key":"Enter","modifiers":0})));
    assert!(link.issue(1, json!({"type":"reject","codec":"hevc"})));
    let change = read_packet(&mut host);
    let capabilities = fields(fields(&change, 19).data(7).unwrap(), 10);
    assert_eq!(capabilities.integer(3), Ok(0));
    assert_eq!(capabilities.integer(4), Ok(1));
    read_refresh(&mut host, 0);
    assert!(matches!(link.next(), Event::State { epoch: 2, .. }));
    frame(&mut host, 0, 11, true); // retired stream
    read_misc(&mut host, 12);
    frame(&mut host, 0, 6, true);
    read_misc(&mut host, 12);
    assert!(matches!(
        link.next(),
        Event::Video {
            epoch: 2,
            codec: Codec::Vp9,
            ..
        }
    ));
    assert!(link.present(2));
    assert!(link.issue(2, json!({"type":"select","index":1})));
    assert_eq!(
        fields(&read_packet(&mut host), 19).data(5),
        Ok(&[8u8, 1][..])
    );
    let capture = read_packet(&mut host);
    assert_eq!(fields(&capture, 19).data(30), Ok(&[26u8, 1, 1][..]));
    read_refresh(&mut host, 1);
    assert!(matches!(
        link.next(),
        Event::State {
            epoch: 3,
            display: 1,
            ..
        }
    ));
    // Stale confirmations and frames are harmless. Even the correct
    // confirmation must not enable input until the new picture is visible.
    send(&mut host, 19, |misc| misc.message(5, |_| {}));
    send(&mut host, 19, |misc| misc.message(5, |d| d.number(1, 1)));
    frame(&mut host, 0, 6, true);
    read_misc(&mut host, 12);
    assert!(!link.present(3));
    send(&mut host, 19, |misc| misc.message(6, |p| p.number(2, 1)));
    read_refresh(&mut host, 1);
    assert!(matches!(
        link.next(),
        Event::State {
            epoch: 4,
            display: 1,
            controllable: true,
            platform: "macOS",
            ..
        }
    ));
    let text = || json!({"type":"text","text":"test"});
    assert!(!link.issue(4, text()));
    frame(&mut host, 1, 6, true);
    read_misc(&mut host, 12);
    assert!(matches!(link.next(), Event::Video { epoch: 4, .. }));
    assert!(link.present(4));
    assert!(!link.issue(2, text()));
    assert!(link.issue(4, text()));
    assert_eq!(
        fields(&read_packet(&mut host), 15).data(6),
        Ok(&b"test"[..])
    );
    // Index zero is a valid explicit selection, including in the packed
    // capture set. A late reply for monitor one cannot steal the new view.
    assert!(link.issue(4, json!({"type":"select","index":0})));
    assert_eq!(fields(&read_packet(&mut host), 19).data(5), Ok(&[8, 0][..]));
    assert_eq!(
        fields(&read_packet(&mut host), 19).data(30),
        Ok(&[26, 1, 0][..])
    );
    read_refresh(&mut host, 0);
    assert!(matches!(
        link.next(),
        Event::State {
            epoch: 5,
            display: 0,
            ..
        }
    ));
    send(&mut host, 19, |misc| misc.message(5, |d| d.number(1, 1)));
    frame(&mut host, 1, 6, true);
    read_misc(&mut host, 12);
    assert!(!link.present(5));
    assert!(!link.issue(4, text()));
    frame(&mut host, 0, 6, true);
    read_misc(&mut host, 12);
    assert!(matches!(link.next(), Event::Video { epoch: 5, .. }));
    assert!(link.present(5));
    send(&mut host, 19, |misc| misc.message(6, |_| {}));
    read_refresh(&mut host, 0);
    assert!(matches!(
        link.next(),
        Event::State {
            epoch: 6,
            controllable: false,
            ..
        }
    ));
    assert!(!link.issue(5, text()));
    host.write_all(&[3]).unwrap();
    link.session.close();
    assert!(matches!(link.next(), Event::Failure(Failure::Closed)));
    let eof = host.read(&mut [0u8]);
    assert!(
        matches!(eof, Ok(0))
            || eof.is_err_and(|err| err.kind() == std::io::ErrorKind::ConnectionReset)
    );
}

#[test]
fn video_byte_budget_and_pointer_backpressure_leave_room_for_release() {
    let (commands, mut rx) = mpsc::channel(MAX_COMMANDS);
    let session = Session {
        commands,
        bus: Arc::default(),
        cancel: CancellationToken::new(),
    };
    let bus = &session.bus;
    assert!(bus.publish(Event::State {
        epoch: 1,
        controllable: true,
        platform: "",
        display: 0,
        displays: vec![]
    }));
    let frame = |size| Event::Video {
        epoch: 1,
        key: true,
        codec: Codec::Vp9,
        pts_us: 1,
        bytes: vec![0; size],
    };
    assert!(bus.publish(frame(MAX_VIDEO_BYTES)));
    assert!(!bus.publish(frame(1)));
    assert!(matches!(
        bus.poll(Duration::ZERO),
        Some(Event::State { .. })
    ));
    assert!(matches!(
        bus.poll(Duration::ZERO),
        Some(Event::Video { .. })
    ));
    assert_eq!(bus.current.lock().unwrap().bytes, 0);
    assert!(session.submit(request(1, json!({"type":"presented"}))));
    let mouse = |action| {
        request(
            1,
            json!({
                "type":"pointer", "x":0.5,"y":0.0,"action":action,"button":1,"dx":0,"dy":0
            }),
        )
    };
    assert!(session.submit(mouse("down")));
    let mut accepted = 0;
    for _ in 0..MAX_COMMANDS {
        if session.submit(mouse("move")) {
            accepted += 1;
        }
    }
    assert!(accepted > 0 && accepted < MAX_COMMANDS - 1);
    assert!(session.submit(mouse("up")));
    assert_eq!(rx.len(), accepted + 2);
    rx.close();
    assert!(!session.submit(mouse("up")));
    session.close();
    assert!(!session.submit(request(1, json!({"type":"presented"}))));
}
