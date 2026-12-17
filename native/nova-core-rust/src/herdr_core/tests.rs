// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0

use super::*;
use crate::session::EventSender;
use serde_json::{Value, json};
use std::sync::{atomic::Ordering, mpsc as sync};

fn fixture() -> (Client, sync::Receiver<String>, Arc<AtomicU64>) {
    let request: StartRequest = serde_json::from_value(json!({
        "host":"fixture","username":"fixture","authentication":{"type":"none"},"herdrCore":true
    }))
    .unwrap();
    assert!(request.herdr_core);
    let (sender, events) = sync::channel();
    let epoch = Arc::new(AtomicU64::new(0));
    let terminal = Arc::new(Mutex::new(
        TerminalState::try_new_herdr(80, 24, None).unwrap(),
    ));
    (
        Client::new(
            &request,
            terminal,
            epoch.clone(),
            EventSender::Ordinary(sender, Default::default()),
        ),
        events,
        epoch,
    )
}

fn receive(client: &mut Client, channel: u32, data: &[u8]) -> Result<Vec<u8>> {
    let mut out = Vec::new();
    client.consume(
        wire::Frame {
            channel,
            kind: wire::DATA,
            body: data,
        },
        &mut out,
    )?;
    Ok(out)
}

fn reply(client: &mut Client, id: u64, result: Value) -> Result<Vec<u8>> {
    receive(
        client,
        0,
        &serde_json::to_vec(&json!({"jsonrpc":"2.0","id":id,"result":result})).unwrap(),
    )
}

fn method(bytes: &[u8]) -> String {
    request(bytes)["method"].as_str().unwrap().to_string()
}

fn hello() -> Value {
    json!({"generation":1,"framed":true,"core":{"id":"core-a"},
        "methods":["events.subscribe","terminal.attach","terminal.run","server.status"],
        "features":["automatic_input"]})
}

fn browse(client: &mut Client) {
    assert_eq!(
        method(&reply(client, 1, hello()).unwrap()),
        "events.subscribe"
    );
    let rows = json!({"channel":7,"seq":11,"terminals":[
        {"address":"t1","state":"live","title":"\u{1b}work"},
        {"address":"t2","state":"live","reason":"spawn_pending"},
        {"address":"t3","state":"finished"},
        {"address":"alias/t1","state":"live"}
    ]});
    assert!(reply(client, 2, rows).unwrap().is_empty());
}

fn select(id: &str) -> Command {
    Command::HerdrCoreAttach(Attach {
        core_id: "core-a".into(),
        terminal_id: id.into(),
        ..Default::default()
    })
}

fn attached(client: &mut Client) {
    browse(client);
    let mut out = Vec::new();
    client.command(select("t1"), &mut out).unwrap();
    assert_eq!(method(&out), "terminal.attach");
    let bytes = reply(
        client,
        3,
        json!({"channel":8,"terminal":{"address":"t1","state":"live"},"automatic_input":true}),
    )
    .unwrap();
    assert_eq!(&bytes[..5], &[8, 0, 0, 0, wire::RESIZE]);
}

fn input(epoch: u64) -> Command {
    Command::Input {
        base64: "YQ==".into(),
        shell_epoch: 0,
        herdr_target_epoch: Some(epoch),
    }
}

#[test]
fn parses_split_hello_headers_and_coalesced_frames() {
    let mut stream = b"hello\n".to_vec();
    wire::frame(&mut stream, 0, wire::DATA, b"reply");
    wire::frame(&mut stream, 11, wire::DATA, b"body");
    for size in 1..=stream.len() {
        let mut reader = wire::Reader::default();
        let mut frames = Vec::new();
        for chunk in stream.chunks(size) {
            reader.push(chunk).unwrap();
            while let Some(msg) = reader.next().unwrap() {
                frames.push((msg.channel, msg.body.to_vec()));
            }
        }
        assert_eq!(
            frames,
            [
                (0, b"hello".to_vec()),
                (0, b"reply".to_vec()),
                (11, b"body".to_vec())
            ]
        );
    }
}

#[test]
fn rejects_oversize_frames_and_unexpected_kinds_from_header() {
    for (channel, kind, len) in [
        (0u32, 0, u32::MAX),
        (7, 0, 256 * 1024 + 1),
        (11, wire::FOCUS, 1),
        (0, wire::CLOSE, 0),
    ] {
        let mut reader = wire::Reader::default();
        let mut header = b"{}\n".to_vec();
        header.extend_from_slice(&channel.to_le_bytes());
        header.push(kind);
        header.extend_from_slice(&len.to_le_bytes());
        reader.push(&header).unwrap();
        assert!(reader.next().unwrap().is_some());
        assert!(reader.next().is_err());
    }
}

#[test]
fn verifies_capabilities_and_limits_before_offering_terminals() {
    for (field, value) in [
        ("framed", json!(false)),
        ("generation", json!(2)),
        ("methods", json!(["terminal.attach"])),
        ("core", json!({"id":""})),
    ] {
        let (mut client, _, _) = fixture();
        let mut body = hello();
        body[field] = value;
        assert!(reply(&mut client, 1, body).is_err());
    }
    let (mut client, _, _) = fixture();
    reply(&mut client, 1, hello()).unwrap();
    let rows = vec![json!({}); 1025];
    assert!(
        reply(
            &mut client,
            2,
            json!({"channel":1,"seq":1,"terminals":rows})
        )
        .is_err()
    );
}

#[test]
fn offers_only_local_live_terminals_and_rejects_replaced_core() {
    let (mut client, events, _) = fixture();
    browse(&mut client);
    let inventory: Value = serde_json::from_str(&events.try_recv().unwrap()).unwrap();
    assert_eq!(
        inventory["payload"],
        json!({"coreId":"core-a","canCreate":true,"canUpload":false,"machines":[],"spaces":[],"terminals":[{"id":"t1","label":"work","title":"work"}]})
    );
    for cmd in [
        select("alias/t1"),
        select("t2"),
        select("t3"),
        select("t9"),
        Command::HerdrCoreAttach(Attach {
            core_id: "core-b".into(),
            terminal_id: "t1".into(),
            ..Default::default()
        }),
        Command::HerdrCoreCreate(Creation {
            core_id: "core-b".into(),
            ..Default::default()
        }),
    ] {
        let mut out = Vec::new();
        assert!(client.command(cmd, &mut out).is_err());
        assert!(out.is_empty());
    }
}

#[test]
fn creation_uses_exactly_once_and_waits_for_both_observations() {
    let created = b"{\"jsonrpc\":\"2.0\",\"method\":\"event\",\"params\":{\"seq\":12,\"type\":\"created\",\"terminal\":\"t5\",\"data\":{\"address\":\"t5\",\"state\":\"live\"}}}\n";
    for first_event in [false, true] {
        let (mut client, _, _) = fixture();
        browse(&mut client);
        let mut out = Vec::new();
        let create = || {
            Command::HerdrCoreCreate(Creation {
                core_id: "core-a".into(),
                ..Default::default()
            })
        };
        client.command(create(), &mut out).unwrap();
        assert_eq!(method(&out), "terminal.run");
        out.clear();
        client.command(create(), &mut out).unwrap();
        assert!(out.is_empty());
        if first_event {
            let credit = receive(&mut client, 7, created).unwrap();
            assert_eq!(credit[4], wire::CREDIT);
        }
        let run = reply(&mut client, 3, json!({"address":"t5","state":"live"})).unwrap();
        if first_event {
            assert_eq!(method(&run), "terminal.attach");
        } else {
            assert!(run.is_empty());
            assert_eq!(
                receive(&mut client, 7, &created[..14]).unwrap()[4],
                wire::CREDIT
            );
            assert_eq!(
                method(&receive(&mut client, 7, &created[14..]).unwrap()),
                "terminal.attach"
            );
        }
        assert!(
            reply(
                &mut client,
                4,
                json!({"channel":8,"terminal":{"address":"t1","state":"live"}})
            )
            .is_err()
        );
    }
}

#[test]
fn first_paint_publishes_epoch_and_input_rejects_stale_and_unfocused_views() {
    let (mut client, events, epoch) = fixture();
    attached(&mut client);
    assert!(receive(&mut client, 8, b"").unwrap().is_empty());
    assert_eq!(epoch.load(Ordering::Acquire), 0);
    let mut out = Vec::new();
    client.command(input(1), &mut out).unwrap();
    assert!(out.is_empty());
    assert!(!events.try_iter().any(|s| s.contains("\"type\":\"ready\"")));
    let credit = receive(&mut client, 8, b"prompt").unwrap();
    assert_eq!(credit, [8, 0, 0, 0, wire::CREDIT, 4, 0, 0, 0, 6, 0, 0, 0]);
    assert_eq!(epoch.load(Ordering::Acquire), 1);
    let ready: Value = serde_json::from_str(&events.try_recv().unwrap()).unwrap();
    assert_eq!(ready["type"], "ready");
    assert_eq!(
        ready["payload"],
        json!({"coreId":"core-a","terminalId":"t1","epoch":1})
    );
    client.command(input(2), &mut out).unwrap();
    assert!(out.is_empty());
    client.command(input(1), &mut out).unwrap();
    assert_eq!(out, [8, 0, 0, 0, wire::DATA, 1, 0, 0, 0, b'a']);
    client
        .command(
            Command::HerdrDisplay {
                improve_text_contrast: false,
                focused: false,
            },
            &mut out,
        )
        .unwrap();
    out.clear();
    client.command(input(1), &mut out).unwrap();
    assert!(out.is_empty());
    let close = client.close();
    assert_eq!(epoch.load(Ordering::Acquire), 0);
    assert_eq!(
        close,
        [
            8,
            0,
            0,
            0,
            wire::CLOSE,
            0,
            0,
            0,
            0,
            7,
            0,
            0,
            0,
            wire::CLOSE,
            0,
            0,
            0,
            0
        ]
    );
}

#[test]
fn missed_snapshot_and_lost_target_cannot_redirect_input() {
    let (mut client, _, _) = fixture();
    attached(&mut client);
    let snapshot = b"{\"jsonrpc\":\"2.0\",\"method\":\"missed\",\"params\":{\"seq\":16,\"terminals\":[{\"address\":\"t1\",\"state\":\"live\"}]}}\n";
    receive(&mut client, 7, snapshot).unwrap();
    let old = b"{\"jsonrpc\":\"2.0\",\"method\":\"event\",\"params\":{\"seq\":15,\"type\":\"removed\",\"terminal\":\"t1\"}}\n";
    receive(&mut client, 7, old).unwrap();
    let lost = b"{\"jsonrpc\":\"2.0\",\"method\":\"event\",\"params\":{\"seq\":17,\"type\":\"lost\",\"terminal\":\"t1\"}}\n";
    assert!(receive(&mut client, 7, lost).is_err());
}

#[test]
fn discovery_checks_path_and_marker() {
    assert!(discovery("hc").is_err());
    assert!(discovery("/path/\n").is_err());
    assert!(bridge_command(b"no marker", "").is_err());
    assert!(bridge_command(b"\x1eNOVA_CORE_EXEC_V1\x1f/other/hc", "/fixture/hc").is_err());
    assert_eq!(
        bridge_command(b"banner\x1eNOVA_CORE_EXEC_V1\x1f/fixture/hc", "/fixture/hc").unwrap(),
        "printf '\\036NOVA_HERDR_BRIDGE_V1\\037'; exec '/fixture/hc' connect --session default"
    );
}

#[test]
fn health_requires_the_pending_probe_and_same_core() {
    let (mut client, events, _) = fixture();
    attached(&mut client);
    receive(&mut client, 8, b"prompt").unwrap();
    let mut bytes = Vec::new();
    for nonce in ["first", "second"] {
        bytes.clear();
        client
            .command(
                Command::HerdrProbe {
                    nonce: nonce.to_owned(),
                },
                &mut bytes,
            )
            .unwrap();
        assert_eq!(method(&bytes), "server.status");
    }
    reply(&mut client, 4, json!({"core":{"id":"core-a"}})).unwrap();
    assert!(!events.try_iter().any(|s| s.contains("herdr_health")));
    reply(&mut client, 5, json!({"core":{"id":"core-a"}})).unwrap();
    let pong: Value = serde_json::from_str(&events.try_recv().unwrap()).unwrap();
    assert_eq!(pong["payload"], json!({"nonce":"second","healthy":true}));
    assert!(reply(&mut client, 5, json!({"core":{"id":"changed"}})).is_err());
}

/// Only the isolated loopback server created by scripts/test-herdr-core.py.
/// Exercise the real SSH channel, framed Core, actor and bounded event queue.
#[test]
#[ignore = "requires scripts/test-herdr-core.py --host --hc /path/to/hc"]
fn isolated_core_ssh() {
    use crate::session::{SessionEntry, SessionKind, manager};
    use base64::{Engine, engine::general_purpose::STANDARD};
    use std::io::Write;
    use std::net::{Ipv4Addr, TcpStream};
    use std::time::Instant;

    fn next(session: &SessionEntry, kind: &str) -> Value {
        let start = Instant::now();
        loop {
            assert!(
                start.elapsed() < Duration::from_secs(16),
                "timeout waiting for {kind}"
            );
            let body = session.poll_event(500);
            if body.is_empty() {
                continue;
            }
            let event: Value = serde_json::from_str(&body).unwrap();
            if event["type"] == kind {
                return event["payload"].clone();
            }
            assert!(
                matches!(
                    event["type"].as_str(),
                    Some(
                        "authenticated" | "connected" | "snapshot_changed" | "herdr_core_inventory"
                    )
                ),
                "received {} ({}) awaiting {kind}",
                event["type"],
                event["category"]
            );
        }
    }
    let token = std::env::var("NOVA_TEST_CORE_TOKEN").unwrap();
    assert!(token.len() == 32 && token.bytes().all(|b| b.is_ascii_hexdigit()));
    let port: u16 = std::env::var("NOVA_TEST_CORE_PORT")
        .unwrap()
        .parse()
        .unwrap();
    let request = json!({
        "host":"herdr-core-fixture.invalid","username":"fixture","herdrCore":true,
        "authentication":{"type":"password","password":token},
        "expectedHostKey":std::env::var("NOVA_TEST_CORE_KEY").unwrap(),
        "herdrExecutable":format!("/fixture/{token}/hc"),
    });
    let stream = TcpStream::connect((Ipv4Addr::LOCALHOST, port)).unwrap();
    let id = manager()
        .start(stream.into(), &request.to_string(), SessionKind::Herdr)
        .unwrap();
    let session = manager().get(id).unwrap();
    let send = |command: Value| assert!(session.send_herdr_json(&command.to_string()));
    let mut inventory = next(&session, "herdr_core_inventory");
    while inventory["spaces"].as_array().unwrap().is_empty() {
        inventory = next(&session, "herdr_core_inventory");
    }
    let core = inventory["coreId"].as_str().unwrap();
    let owner = inventory["machines"][0]["id"].as_str().unwrap();
    assert_ne!(core, owner);
    assert_eq!(inventory["terminals"][0]["machineCoreId"], owner);
    assert_eq!(inventory["terminals"][0]["id"], "peer/t1");
    assert_eq!(inventory["terminals"][0]["spaceId"], "lab");
    assert_eq!(
        inventory["spaces"][0]["tabs"][0]["terminals"],
        json!(["peer/t1"])
    );
    assert_eq!(inventory["canUpload"], true);
    send(json!({"type":"herdr_core_create","coreId":core}));
    assert_eq!(
        next(&session, "ready"),
        json!({"coreId":core,"terminalId":"t1","epoch":1})
    );
    // A missing receipt must not stall the viewer or trigger a retry.
    let mut interrupted = tempfile::tempfile().unwrap();
    interrupted.write_all(b"private fixture\n").unwrap();
    let cancel =
        json!({"coreId":core,"terminalId":"t1","epoch":1,"name":"cancel.txt","requestId":8});
    assert!(session.send_herdr_upload(&cancel.to_string(), interrupted.into()));
    send(json!({"type":"herdr_probe","nonce":"during-upload"}));
    assert_eq!(next(&session, "herdr_health")["nonce"], "during-upload");
    send(json!({"type":"herdr_core_upload_cancel","requestId":8}));
    let cancelled = next(&session, "herdr_core_upload_result");
    assert_eq!(
        cancelled,
        json!({"ok":false,"requestId":8,"error":"cancelled"})
    );
    send(json!({"type":"herdr_core_create","coreId":core,"name":"second","cwd":"/","epoch":1}));
    assert_eq!(
        next(&session, "ready"),
        json!({"coreId":core,"terminalId":"t2","epoch":2})
    );
    let stale = json!({"type":"input","base64":STANDARD.encode("echo NOVA_STALE\r"),"herdr_target_epoch":1});
    send(stale);
    assert_eq!(next(&session, "herdr_input_stale")["currentEpoch"], 2);
    let data = b"private fixture\n";
    let mut fd = tempfile::tempfile().unwrap();
    fd.write_all(data).unwrap();
    let mut metadata =
        json!({"coreId":core,"terminalId":"t2","epoch":1,"requestId":9,"name":"fixture.txt"});
    assert!(!session.send_herdr_upload(&metadata.to_string(), fd.try_clone().unwrap().into()));
    metadata["epoch"] = json!(2);
    assert!(session.send_herdr_upload(&metadata.to_string(), fd.into()));
    let receipt = next(&session, "herdr_core_upload_result");
    assert_eq!(receipt["ok"], true);
    assert_eq!(receipt["bytes"], data.len());
    assert!(receipt["path"].as_str().unwrap().ends_with("/fixture.txt"));
    let input = concat!(
        "sh -c 'sleep 1; printf \"\\033]7501;state=working:id=build\\007",
        "\\033]7501;state=blocked:id=build:kind=permission\\007\"; read fixture'\r",
    );
    send(json!({"type":"input","base64":STANDARD.encode(input),"herdr_target_epoch":2}));
    let alert = next(&session, "herdr_core_status");
    assert_eq!(alert["reason"], "permission");
    assert_eq!(alert["terminalId"], "t2");
    assert_eq!(alert["recordId"], "build");
    send(json!({"type":"herdr_core_attach","coreId":core,"terminalId":"t1","epoch":2}));
    assert_eq!(
        next(&session, "ready"),
        json!({"coreId":core,"terminalId":"t1","epoch":3})
    );
    send(
        json!({"type":"herdr_core_attach","coreId":core,"machineCoreId":owner,"terminalId":"peer/t1","epoch":3}),
    );
    assert_eq!(
        next(&session, "ready"),
        json!({"coreId":core,"terminalId":"peer/t1","machineCoreId":owner,"epoch":4})
    );
    let mut remote = tempfile::tempfile().unwrap();
    remote.write_all(data).unwrap();
    let upload = json!({"coreId":core,"terminalId":"peer/t1","machineCoreId":owner,
        "epoch":4,"requestId":10,"name":"fixture.txt"});
    assert!(session.send_herdr_upload(&upload.to_string(), remote.into()));
    assert_eq!(next(&session, "herdr_core_upload_result")["ok"], true);
    send(json!({"type":"input","base64":STANDARD.encode(input),"herdr_target_epoch":4}));
    let remote_alert = next(&session, "herdr_core_status");
    assert_eq!(remote_alert["machineCoreId"], owner);
    assert_eq!(remote_alert["terminalId"], "peer/t1");
    assert_eq!(remote_alert["reason"], "permission");
    send(json!({"type":"herdr_probe","nonce":"fixture"}));
    assert_eq!(next(&session, "herdr_health")["healthy"], true);
    send(json!({"type":"close"}));
    next(&session, "closed");
    manager().release(id);
    drop(session);

    // A new SSH connection receives the Inbox baseline, never a replayed
    // notification. It may reattach only the same gateway, owner and terminal.
    let stream = TcpStream::connect((Ipv4Addr::LOCALHOST, port)).unwrap();
    let id = manager()
        .start(stream.into(), &request.to_string(), SessionKind::Herdr)
        .unwrap();
    let session = manager().get(id).unwrap();
    let inventory = next(&session, "herdr_core_inventory");
    assert_eq!(inventory["coreId"], core);
    let rows = inventory["terminals"].as_array().unwrap();
    for terminal in ["t2", "peer/t1"] {
        let row = rows.iter().find(|r| r["id"] == terminal).unwrap();
        assert_eq!(row["status"]["state"], "blocked");
        assert_eq!(row["status"]["kind"], "permission");
    }
    assert!(
        session.send_herdr_json(
            &json!({"type":"herdr_core_attach","coreId":core,
        "machineCoreId":owner,"terminalId":"peer/t1"})
            .to_string()
        )
    );
    assert_eq!(next(&session, "ready")["machineCoreId"], owner);
    assert!(session.send_herdr_json(r#"{"type":"close"}"#));
    next(&session, "closed");
    manager().release(id);
}

fn request(bytes: &[u8]) -> Value {
    assert_eq!(bytes[..5], [0; 5]);
    let len = u32::from_le_bytes(bytes[5..9].try_into().unwrap()) as usize;
    serde_json::from_slice(&bytes[9..9 + len]).unwrap()
}

fn updates(client: &mut Client, items: Vec<Value>) -> Result<Vec<u8>> {
    let mut stream = vec![];
    for params in items {
        serde_json::to_writer(
            &mut stream,
            &json!({"jsonrpc":"2.0","method":"event","params":params}),
        )
        .unwrap();
        stream.push(b'\n');
    }
    receive(client, 7, &stream)
}

fn events(receiver: &sync::Receiver<String>, kind: &str) -> Vec<Value> {
    receiver
        .try_iter()
        .map(|s| serde_json::from_str::<Value>(&s).unwrap())
        .filter(|v| v["type"] == kind)
        .map(|v| v["payload"].clone())
        .collect()
}

#[test]
fn switch_closes_only_the_old_viewer_and_revokes_its_epoch_before_new_bytes() {
    let (mut client, stream, epoch) = fixture();
    attached(&mut client);
    receive(&mut client, 8, b"old prompt").unwrap();
    updates(
        &mut client,
        vec![json!({"seq":12,"type":"created","terminal":"t5",
        "data":{"address":"t5","state":"live"}})],
    )
    .unwrap();
    let mut out = vec![];
    let switch = |epoch| {
        Command::HerdrCoreAttach(Attach {
            core_id: "core-a".into(),
            terminal_id: "t5".into(),
            epoch,
            ..Default::default()
        })
    };
    assert!(client.command(switch(0), &mut out).is_err());
    assert!(out.is_empty());
    client.command(switch(1), &mut out).unwrap();
    assert_eq!(out[..9], [8, 0, 0, 0, wire::CLOSE, 0, 0, 0, 0]);
    let attach = request(&out[9..]);
    assert_eq!(attach["params"]["history"], 200);
    assert_eq!(attach["params"]["terminal"], "t5");
    assert_eq!(epoch.load(Ordering::Acquire), 0);
    assert!(
        receive(&mut client, 8, b"late old output")
            .unwrap()
            .is_empty()
    );
    out.clear();
    client.command(input(1), &mut out).unwrap();
    assert!(out.is_empty());
    reply(
        &mut client,
        4,
        json!({"channel":9,"terminal":{"address":"t5","state":"live"}}),
    )
    .unwrap();
    assert_eq!(epoch.load(Ordering::Acquire), 0);
    assert!(
        receive(&mut client, 8, b"still old output")
            .unwrap()
            .is_empty()
    );
    client
        .consume(
            wire::Frame {
                channel: 8,
                kind: wire::CLOSE,
                body: &[],
            },
            &mut out,
        )
        .unwrap();
    receive(&mut client, 9, b"new prompt").unwrap();
    assert_eq!(epoch.load(Ordering::Acquire), 2);
    client.command(input(1), &mut out).unwrap();
    client
        .command(Command::TerminalScroll { rows: 5 }, &mut out)
        .unwrap();
    assert!(out.is_empty());
    client.command(input(2), &mut out).unwrap();
    assert_eq!(out, [9, 0, 0, 0, wire::DATA, 1, 0, 0, 0, b'a']);
    assert_eq!(
        events(&stream, "ready"),
        vec![
            json!({"coreId":"core-a","terminalId":"t1","epoch":1}),
            json!({"coreId":"core-a","terminalId":"t5","epoch":2})
        ]
    );
}

fn registry(owner: &str) -> Value {
    json!({"machines":[{"name":"box","id":owner,"state":"connected"}]})
}
fn start_relay(client: &mut Client, machines: Value) {
    let mut capability = hello();
    capability["methods"]
        .as_array_mut()
        .unwrap()
        .push(json!("machine.list"));
    reply(client, 1, capability).unwrap();
    let calls = reply(
        client,
        2,
        json!({"channel":7,"seq":1,"terminals":[
            {"address":"box/t1","state":"live","title":"local to original owner"}
        ]}),
    )
    .unwrap();
    assert_eq!(method(&calls), "machine.list");
    reply(client, 3, machines).unwrap();
}
fn choose_box() -> Command {
    Command::HerdrCoreAttach(Attach {
        core_id: "core-a".into(),
        terminal_id: "box/t1".into(),
        machine_core_id: Some("permanent".into()),
        epoch: 0,
    })
}

#[test]
fn rejected_duplicate_temporary_or_reassigned_relay_never_inherits_a_terminal() {
    let mut ambiguous = registry("permanent");
    ambiguous["machines"]
        .as_array_mut()
        .unwrap()
        .push(json!({"name":"box","id":"other","state":"connected"}));
    let mut shadowed = registry("permanent");
    shadowed["machines"]
        .as_array_mut()
        .unwrap()
        .push(json!({"name":"permanent","id":"other","state":"connected"}));
    let mut temporary = registry("permanent");
    temporary["machines"][0]["temporary"] = json!(true);
    for bad in [ambiguous, shadowed, temporary] {
        let (mut client, stream, _) = fixture();
        start_relay(&mut client, bad);
        assert_eq!(
            events(&stream, "herdr_core_inventory")[0]["terminals"],
            json!([])
        );
        assert!(client.command(choose_box(), &mut vec![]).is_err());
    }
    let (mut client, stream, _) = fixture();
    start_relay(&mut client, registry("permanent"));
    let _ = events(&stream, "herdr_core_inventory");
    let request = updates(&mut client, vec![json!({"seq":2,"type":"machine"})]).unwrap();
    assert_eq!(method(&request), "machine.list");
    reply(&mut client, 4, registry("replacement")).unwrap();
    assert_eq!(
        events(&stream, "herdr_core_inventory")[0]["terminals"],
        json!([])
    );
}

#[test]
fn a_pinned_relay_requires_fresh_ownership_and_uses_the_persistent_wire_address() {
    for replaced in [false, true] {
        let (mut client, _, _) = fixture();
        start_relay(&mut client, registry("permanent"));
        let mut out = vec![];
        client.command(choose_box(), &mut out).unwrap();
        assert_eq!(method(&out), "machine.list");
        if replaced {
            assert!(reply(&mut client, 4, registry("new-owner")).is_err());
            continue;
        }
        let attach = reply(&mut client, 4, registry("permanent")).unwrap();
        assert_eq!(request(&attach)["params"]["terminal"], "permanent/t1");
        reply(
            &mut client,
            5,
            json!({"channel":8,"terminal":{"address":"box/t1","state":"live"}}),
        )
        .unwrap();
        receive(&mut client, 8, b"prompt").unwrap();
        let refresh = updates(&mut client, vec![json!({"seq":2,"type":"machine"})]).unwrap();
        assert_eq!(method(&refresh), "machine.list");
        out.clear();
        client.command(input(1), &mut out).unwrap();
        assert!(out.is_empty());
        assert!(reply(&mut client, 6, registry("new-owner")).is_err());
    }
}

#[test]
fn workspace_creation_revalidates_local_folder_and_only_sends_an_interactive_shell() {
    for changed in [true, false] {
        let (mut client, stream, _) = fixture();
        let mut intro = hello();
        intro["methods"]
            .as_array_mut()
            .unwrap()
            .push(json!("doc.get"));
        reply(&mut client, 1, intro).unwrap();
        let calls=reply(&mut client,2,json!({"channel":7,"seq":5,"terminals":[
            {"address":"t1","state":"live"},{"address":"t2","state":"live"},{"address":"t3","state":"live"}
        ]})).unwrap();
        assert_eq!(method(&calls), "doc.get");
        let mut doc = json!({"value":{"spaces":[{"id":"local","folder":"/tmp/my workspace","tabs":[{"root":{
            "type":"mod","content":{"terminal":"t3"},
            "children":[{"type":"block","content":{"terminal":"t1"}}],
            "floating":[{"content":{"terminal":"t2"}},{"content":{"terminal":"t1"}}]
        }}]}]}});
        reply(&mut client, 3, doc.clone()).unwrap();
        let inventory = events(&stream, "herdr_core_inventory").pop().unwrap();
        assert_eq!(
            inventory["spaces"][0]["tabs"][0]["terminals"],
            json!(["t1", "t2"])
        );
        assert_eq!(inventory["spaces"][0]["name"], "my workspace");
        assert_eq!(inventory["terminals"][0]["spaceId"], "local");
        let mut out = vec![];
        client
            .command(
                Command::HerdrCoreCreate(Creation {
                    core_id: "core-a".into(),
                    name: Some("fresh".into()),
                    space_id: Some("local".into()),
                    ..Default::default()
                }),
                &mut out,
            )
            .unwrap();
        assert_eq!(method(&out), "doc.get");
        if changed {
            doc["value"]["spaces"][0]["folder"] = json!("/different");
            assert!(reply(&mut client, 4, doc).is_err());
        } else {
            let run = request(&reply(&mut client, 4, doc).unwrap());
            assert_eq!(run["method"], "terminal.run");
            assert_eq!(
                run["params"],
                json!({"name":"fresh","cwd":"/tmp/my workspace","labels":{"herdr.space":"local"}})
            );
        }
    }
}

#[test]
fn semantic_events_are_ordered_after_silent_inventory_and_missed_baselines() {
    let (mut client, stream, _) = fixture();
    reply(&mut client, 1, hello()).unwrap();
    reply(
        &mut client,
        2,
        json!({"channel":7,"seq":1,"terminals":[{
            "address":"t1","state":"live","status":{"state":"done"},
            "records":{"build":{"state":"blocked","kind":"permission"}}
        }]}),
    )
    .unwrap();
    let baseline: Value = serde_json::from_str(&stream.try_recv().unwrap()).unwrap();
    assert_eq!(
        baseline["payload"]["terminals"][0]["status"]["state"],
        "blocked"
    );
    assert!(stream.try_recv().is_err());
    let status = |seq: u64, state: &str, kind: &str| {
        json!({"seq":seq,"type":"status","terminal":"t1","data":{
            "status":{"state":"done"},
            "records":{"build":{"state":state,"kind":kind,"title":"\u{001b}demo"}}
        }})
    };
    updates(
        &mut client,
        vec![
            status(2, "blocked", "permission"),
            status(3, "working", ""),
            status(4, "blocked", "question"),
            status(5, "blocked", "question"),
            status(6, "done", ""),
            status(7, "working", ""),
            status(8, "done", ""),
            status(9, "error", ""),
        ],
    )
    .unwrap();
    let inventory: Value = serde_json::from_str(&stream.try_recv().unwrap()).unwrap();
    assert_eq!(inventory["type"], "herdr_core_inventory");
    assert_eq!(
        inventory["payload"]["terminals"][0]["status"]["state"],
        "error"
    );
    let alerts = events(&stream, "herdr_core_status");
    assert_eq!(alerts.len(), 4);
    for (item, (reason, seq)) in alerts.iter().zip([
        ("question", 4),
        ("completed", 6),
        ("completed", 8),
        ("failed", 9),
    ]) {
        assert_eq!(item["recordId"], "build");
        assert_eq!(item["title"], "demo");
        assert_eq!(item["reason"], reason);
        assert_eq!(item["sequence"], seq);
    }
    let missed=b"{\"jsonrpc\":\"2.0\",\"method\":\"missed\",\"params\":{\"seq\":15,\"terminals\":[{\"address\":\"t1\",\"state\":\"live\",\"status\":{\"state\":\"blocked\"}}]}}\n";
    receive(&mut client, 7, missed).unwrap();
    assert!(events(&stream, "herdr_core_status").is_empty());
    assert!(updates(&mut client, vec![status(17, "done", "")]).is_err());
}
