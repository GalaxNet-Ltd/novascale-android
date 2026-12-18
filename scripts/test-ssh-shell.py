#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Run Android or Rust SSH shell checks against a disposable loopback server.

Requires Paramiko, Linux, tmux and either Cargo (--host) or installed
debug and androidTest APKs (--serial). Only
fixed fixture commands run on the host. Device input never enters a shell.
"""
import argparse
import base64
import hashlib
import json
import logging
import os
from pathlib import Path
import pty
import queue
import secrets
import select
import shlex
import socketserver
import subprocess
import tempfile
import termios
import threading
import time

import paramiko
from paramiko.common import MSG_CHANNEL_REQUEST, MSG_GLOBAL_REQUEST, cMSG_REQUEST_FAILURE, cMSG_REQUEST_SUCCESS
from fixture_sftp import UploadServer


class ShellFixture(paramiko.ServerInterface):
    def __init__(self, server):
        self.server = server
        self.attempt = 0
        self.ptys = set()
        self.pending = {}
        self.requests = queue.Queue()
        self.held = threading.Event()
        self.upload_only = False
        self.herdr_client = None
        self.subscription = None

    def check_auth_none(self, username):
        self.user = username
        if self.server.host_checks:
            return paramiko.AUTH_SUCCESSFUL if username == "host-probe" else paramiko.AUTH_FAILED
        if username in self.server.paste_dials:
            with self.server.lock:
                self.server.paste_dials[username] += 1
                self.upload_only = self.server.paste_dials[username] > 1
            return paramiko.AUTH_SUCCESSFUL
        if username == "lifecycle":
            with self.server.lock:
                self.server.recovery_dials += 1
                self.attempt = self.server.recovery_dials
            return paramiko.AUTH_SUCCESSFUL if self.attempt <= 2 else paramiko.AUTH_FAILED
        users = ("plain", "alerts", "herdr-alerts", "missing", "fixture")
        return paramiko.AUTH_SUCCESSFUL if username in users else paramiko.AUTH_FAILED

    def check_channel_request(self, kind, chanid):
        return paramiko.OPEN_SUCCEEDED if kind == "session" else paramiko.OPEN_FAILED_ADMINISTRATIVELY_PROHIBITED

    def check_channel_pty_request(self, channel, *args):
        if self.upload_only:
            self.server.failed.set()
            return False
        self.ptys.add(channel)
        return True

    def check_channel_subsystem_request(self, channel, name):
        if not self.upload_only or name != "sftp":
            self.server.failed.set()
            return False
        return super().check_channel_subsystem_request(channel, name)

    def check_channel_exec_request(self, channel, command):
        text = command.decode("utf-8")
        if channel in self.ptys or "remote-api-bridge" in text:
            name = self.server.herdr.name if self.server.herdr else "dev"
            prefix = ["exec", "/fixture/herdr", "--session", "upload-test" if self.user == "paste" else name]
            argv = shlex.split(text)
            if channel in self.ptys and argv == prefix + ["client"]:
                self.herdr_client = channel
            elif "remote-api-bridge" in text:
                if (self.herdr_client is None or channel in self.ptys
                        or argv != prefix + ["remote-api-bridge"]):
                    self.server.failed.set()
                    return False
                # Exercise hosts which do not permit an additional exec channel.
                if self.user != "herdr-alerts" or self.herdr_client.closed:
                    self.server.bridge_denied.set()
                    return False
        self.pending[channel] = text
        return True

    def check_channel_shell_request(self, channel):
        self.pending[channel] = None
        return True

    def install(self, transport):
        # Paramiko calls the server hooks before sending SSH_MSG_CHANNEL_SUCCESS.
        # Wait for that acknowledgment so a fast probe cannot close prematurely.
        handlers = transport._channel_handler_table.copy()
        original = handlers[MSG_CHANNEL_REQUEST]

        def dispatch(channel, message):
            original(channel, message)
            if channel in self.pending:
                self.requests.put((channel, self.pending.pop(channel)))

        handlers[MSG_CHANNEL_REQUEST] = dispatch
        transport._channel_handler_table = handlers

        # Exercise both valid SSH global replies, a late reply after cancellation
        # and a socket that remains open but silently drops a keepalive.
        global_handlers = transport._handler_table.copy()
        original_global = global_handlers[MSG_GLOBAL_REQUEST]

        def dispatch_global(message):
            if self.user not in ("lifecycle", "host-probe"):
                return original_global(message)
            if (message.get_text() != "keepalive@openssh.com" or not message.get_boolean()
                    or message.get_remainder() or self.attempt > 1):
                self.server.failed.set()
                raise RuntimeError("Unexpected SSH global request")
            with self.server.lock:
                self.server.probes += 1
                count = self.server.probes
            if count == 3:
                self.held.set()
                time.sleep(1.2)
            if count == 5:
                return
            reply = paramiko.Message()
            reply.add_byte(cMSG_REQUEST_FAILURE if count == 1 else cMSG_REQUEST_SUCCESS)
            transport._send_message(reply)

        global_handlers[MSG_GLOBAL_REQUEST] = dispatch_global
        transport._handler_table = global_handlers


def expect(channel, expected):
    while expected:
        data = channel.recv(len(expected))
        if not data or not expected.startswith(data):
            raise RuntimeError("Unexpected fixture input")
        expected = expected[len(data):]


def expect_document_paste(channel, server, expected_receipts):
    expect(channel, b"F")
    if server.receipts != expected_receipts:
        raise RuntimeError("Missing document receipt before paste")
    channel.sendall(b"NOVA_FILE_READY\r\n")
    expect(channel, shlex.quote(server.upload_paths[-1]).encode())


def herdr_alerts(pty_channel, fixture):
    """Simulate Herdr 0.9.5's read-only JSON requests while the SSH PTY stays live."""
    def line(value):
        return json.dumps(value).encode() + b"\n"

    def rpc(method, params, result):
        channel, command = fixture.requests.get(timeout=8)
        if channel in fixture.ptys or not command or "remote-api-bridge" not in command:
            raise RuntimeError("Expected a separate Herdr API channel")
        channel.settimeout(8)
        with channel.makefile("rb") as stream:
            request = stream.readline(4096)
        if not request.endswith(b"\n") or json.loads(request) != dict(id=method, method=method, params=params):
            raise RuntimeError(f"Unexpected Herdr {method} request")
        channel.sendall(line(dict(id=method, result=result)))
        if method != "events.subscribe":
            channel.send_exit_status(0)
            channel.close()
        return channel

    pane = dict(pane_id="w1:p1", workspace_id="w1")
    changed = "pane.agent_status_changed"
    # A task completed before attachment. Only subsequent work can notify.
    rpc("pane.list", {}, dict(type="pane_list", panes=[dict(pane, agent_status="done", focused=True)]))
    fixture.subscription = rpc("events.subscribe", dict(subscriptions=[
        dict(type=changed, pane_id=pane["pane_id"]), dict(type="pane.created"), dict(type="pane.closed"),
    ]), dict(type="subscription_started"))

    def report(state):
        fixture.subscription.sendall(line(dict(event=changed, data=dict(pane, agent="private", agent_status=state))))

    # No focus bytes until requested. The tab is already hidden when mode 1004 starts.
    expect(pty_channel, b"A")
    pty_channel.sendall(b"\x1b[?1004h")
    expect(pty_channel, b"\x1b[O")
    report("done")  # Repeated baseline.
    report("working")
    report("idle")
    rpc("agent.list", {}, dict(type="agent_list", agents=[dict(pane, agent_status="idle", state_change_seq=3)]))
    report("working")
    report("blocked")
    report("blocked")
    expect(pty_channel, b"B")
    report("working")
    report("idle")
    rpc("agent.list", {}, dict(type="agent_list", agents=[
        dict(pane, agent_status="idle", state_change_seq=7, completion_seq=7),
    ]))
    expect(pty_channel, b"C")
    # The terminal may also relay the same completion. Do not alert twice.
    pty_channel.sendall(b"\x1b]7501;state=working:id=build\x07\x1b]7501;state=done:id=build\x07")
    expect(pty_channel, b"\x1b[I\x02q")
    return 0


class IsolatedHerdr:
    """Start one named server in an empty home and attach to it using the legacy client."""
    def __init__(self, root, executable):
        self.binary = str(Path(executable).expanduser().resolve(strict=True))
        self.root = Path(root)
        self.name = "novascale-test-" + secrets.token_hex(5)
        self.env = dict(HOME=root, TMPDIR=root, PATH="/usr/bin:/bin", TERM="xterm-256color",
                        SHELL="/bin/sh", LANG="C.UTF-8")
        for key in ("CONFIG_HOME", "DATA_HOME", "STATE_HOME", "CACHE_HOME", "RUNTIME_DIR"):
            path = self.root / key
            path.mkdir(mode=0o700)
            self.env["XDG_" + key] = str(path)

    def run(self, *args):
        return subprocess.check_output([self.binary, *args], cwd=self.root, env=self.env, timeout=10)

    def inventory(self):
        raw = self.run("session", "list", "--json")
        if not any(item["name"] == self.name and item["running"] for item in json.loads(raw)["sessions"]):
            raise RuntimeError("Herdr did not retain the disposable session after detach")
        return raw

    def detach(self, initial=False):
        import pexpect
        args = ["--session", self.name]
        if not initial:
            args.append("client")
        with pexpect.spawn(self.binary, args, cwd=str(self.root), env=self.env, dimensions=(24, 80), timeout=7) as client:
            client.expect_exact(b"\x1b[?1049h")
            if initial:
                # A fresh 0.9.5 home shows onboarding. Skip optional integrations.
                client.expect_exact(b"continue")
                client.send(b"\r")
                time.sleep(0.3)
                client.send(b"\x1b")
            time.sleep(0.4)
            client.send(b"\x02q")
            client.expect(pexpect.EOF)
            client.close()
            if client.exitstatus != 0:
                raise RuntimeError("Herdr client failed to detach")
        self.inventory()

    def close(self):
        if (self.root / "CONFIG_HOME" / "herdr" / "sessions" / self.name).is_dir():
            self.run("session", "stop", self.name, "--json")


class IsolatedTmux:
    def __init__(self, root):
        self.command = ["tmux", "-S", root + "/tmux.sock", "-f", "/dev/null", "-u"]
        self.kwargs = dict(cwd=root, env=dict(HOME=root, PATH="/usr/bin:/bin", TERM="xterm-256color",
                                             SHELL="/bin/sh", LANG="C.UTF-8"))
        subprocess.run(self.command + ["new-session", "-d", "-s", "work demo", "sleep 120"],
                       check=True, timeout=5, **self.kwargs)

    def inventory(self):
        return subprocess.check_output(self.command + ["list-sessions", "-F", "#{session_id}:#{pid}:#{session_created}:#{session_name}"],
                                       timeout=5, **self.kwargs)

    def attach(self, channel, fixture):
        attempt = fixture.attempt
        # A real tmux client receives exactly one Ctrl+B d and the fixture
        # returns the client's exit code. The pane runs only a fixed sleep.
        target = self.inventory().split(b":", 1)[0].decode("ascii")
        master, slave = pty.openpty()
        try:
            termios.tcsetwinsize(slave, (24, 80))
            with subprocess.Popen(self.command + ["attach-session", "-t", target], stdin=slave,
                                  stdout=slave, stderr=slave, start_new_session=True, **self.kwargs) as client:
                try:
                    if not select.select([master], [], [], 5)[0] or not os.read(master, 4096):
                        raise RuntimeError("No tmux frame")
                    if attempt:
                        channel.sendall(f"NOVA_ATTACH_{attempt}\r\n".encode("ascii"))
                    if fixture.user == "paste-tmux":
                        channel.settimeout(30)
                        channel.sendall(b"NOVA_CLIENT\r\n")
                        expect_document_paste(channel, fixture.server, ["file", "file", "image", "file"])
                        channel.sendall(b"NOVA_FILE_DONE\r\n")
                    if attempt == 1:
                        # No bytes from a health check may reach the shell. The
                        # explicit question mark is the test's only PTY keystroke.
                        expect(channel, b"?")
                        if fixture.server.probes:
                            raise RuntimeError("Short returns should not start a probe")
                        channel.sendall(b"NOVA_ORIGINAL_ALIVE\r\n")
                        if not fixture.held.wait(8):
                            raise RuntimeError("Missing cancellable health request")
                        channel.sendall(b"NOVA_HELD_PROBE\r\n")
                        channel.settimeout(18)
                        if channel.recv(1):
                            raise RuntimeError("Unexpected PTY bytes during recovery")
                        return None
                    expect(channel, b"\x02d")
                    os.write(master, b"\x02d")
                    return client.wait(timeout=5)
                finally:
                    if client.poll() is None:
                        client.kill()
        finally:
            os.close(master)
            os.close(slave)

    def close(self):
        subprocess.run(self.command + ["kill-server"], timeout=5, check=False, **self.kwargs)


class RekeyUploadServer(UploadServer):
    def __init__(self, server, transport):
        super().__init__(server, server.server.receipts, server.server.upload_paths)
        self.transport = transport
        self.rekeys = server.server.upload_rekeys

    def open(self, path, flags, attr):
        handle = super().open(path, flags, attr)
        if isinstance(handle, paramiko.SFTPHandle):
            # This runs on the SFTP worker. Hold the open reply until the
            # secondary transport rekeys, while the app waits for the handle.
            self.transport.renegotiate_keys()
            self.rekeys.append(path)
        return handle


class Handler(socketserver.BaseRequestHandler):
    def handle(self):
        fixture = ShellFixture(self.server)
        with paramiko.Transport(self.request) as transport:
            transport.use_compression()
            transport.add_server_key(self.server.key)
            transport.set_subsystem_handler("sftp", paramiko.SFTPServer, RekeyUploadServer, transport)
            fixture.install(transport)
            transport.start_server(server=fixture)
            while transport.is_active():
                try:
                    channel, command = fixture.requests.get(timeout=0.2)
                except queue.Empty:
                    continue
                channel.settimeout(10)
                status = self.respond(channel, command, fixture)
                if status is None:
                    return
                channel.send_exit_status(status)
                channel.close()

    def respond(self, channel, command, fixture):
        if fixture.upload_only:
            raise RuntimeError("A file transfer opened a shell or exec channel")
        if fixture.user == "paste":
            return self.paste(channel, command, channel in fixture.ptys)
        if fixture.user == "share":
            if command is not None or channel not in fixture.ptys:
                raise RuntimeError("Unexpected share fixture request")
            channel.settimeout(35)
            channel.sendall(b"NOVA_SHARE_OPEN\r\n")
            expect(channel, b"R")
            if self.server.paste_dials["share"] != 1:
                raise RuntimeError("File transfer started before confirmation")
            channel.sendall(b"NOVA_SHARE_REVIEWED\r\n")
            expect_document_paste(channel, self.server, ["file", "file", "image", "file", "file"])
            channel.sendall(b"NOVA_SHARE_PASTED\r\n")
            expect(channel, b"exit\r")
            self.server.share_done.set()
            return 0
        tmux = self.server.tmux
        herdr = self.server.herdr
        if channel in fixture.ptys:
            if channel is fixture.herdr_client and fixture.user == "herdr-alerts":
                return herdr_alerts(channel, fixture)
            if command is None:
                if fixture.user == "herdr-alerts":
                    if fixture.subscription.recv(1):
                        raise RuntimeError("Unexpected data on retired Herdr bridge")
                    self.server.bridge_closed.set()
                    channel.sendall(b"\x1b[?1004hNOVA_REPLACEMENT\r\n")
                if fixture.user == "paste-tmux":
                    channel.sendall(b"NOVA_PLAIN\r\n")
                if fixture.user == "alerts":
                    channel.sendall(b"\x1b]2;Deploy\x07\x1b]9;4;1;42\x07")
                    expect(channel, b"M")
                    channel.sendall(b"\x1b]9;4;0\x07\x1b]7501;state=working:id=build:progress=27\x07")
                    expect(channel, b"N")
                    channel.sendall(b"\x1b]7501;state=working:id=build\x07\x1b]7501;state=blo")
                    time.sleep(0.08)
                    channel.sendall(b"cked:id=build:kind=permission:title=UGxhbg==:msg=cHJpdmF0ZQ==\x07"
                                    b"\x1b]7501;state=blocked:id=build:kind=permission\x07"
                                    b"\x1b]7501;state=done:id=build\x1b\\"
                                    b"\x1b]0;Cleanup\x07\x1b]7501;state=error:id=build\x07"
                                    b"\x1b]2;\x07")
                if fixture.attempt:
                    if fixture.attempt != 2:
                        raise RuntimeError("Plain shell on the wrong SSH transport")
                    channel.sendall(b"\x1b[?1004hNOVA_PLAIN_2\r\n")
                    expect(channel, b"V")
                    channel.sendall(b"NOVA_STILL_VISIBLE\r\n")
                    expect(channel, b"\x1b[O")
                    channel.sendall(b"NOVA_FOCUS_LOST\r\n")
                    expect(channel, b"\x1b[I")
                    channel.sendall(b"\x1b[?1004lNOVA_FOCUS_GAINED\r\n")
                expect(channel, b"exit\r")
                return 0
            if fixture.user == "host-probe":
                if shlex.split(command) != ["exec", "/fixture/herdr", "--session", "dev", "client"]:
                    raise RuntimeError("Unexpected probe fixture exec")
                if not fixture.held.wait(8):
                    raise RuntimeError("Missing cancellable health request")
                channel.sendall(b"NOVA_HELD_PROBE\r\n")
                if channel.recv(1):
                    raise RuntimeError("The health check sent terminal input")
                self.server.host_finished.set()
                return None
            if fixture.user in ("fixture", "lifecycle", "paste-tmux"):
                argv = shlex.split(command)
                target = tmux.inventory().split(b":", 1)[0].decode("ascii")
                if argv == ["exec", "/fixture/tmux", "-u", "attach-session", "-t", target]:
                    return tmux.attach(channel, fixture)
                if fixture.user != "paste-tmux" and argv == ["exec", "/fixture/herdr", "--session", herdr.name if herdr else "dev", "client"]:
                    expect(channel, b"\x02q")
                    if herdr:
                        herdr.detach()
                    return 0
        elif command and fixture.user != "plain":
            if "NOVA_TMUX_V1" in command:
                if fixture.user == "missing" and "/missing/tmux" in command:
                    self.server.missing.set()
                    return 127
                if "/fixture/tmux" in command:
                    channel.sendall(b"\x1eNOVA_TMUX_V1\x1f/fixture/tmux\x1eNOVA_SESSIONS_V1\x1f" + tmux.inventory())
                    return 0
            if "NOVA_EXEC_V1" in command and "/fixture/herdr" in command:
                sessions = (herdr.inventory() if herdr else
                            b'{"sessions":[{"name":"idle","running":false},{"name":"dev","running":true}]}')
                channel.sendall(b'\x1eNOVA_EXEC_V1\x1f/fixture/herdr\x1eNOVA_SESSIONS_V1\x1f' + sessions)
                return 0
        raise RuntimeError("Unexpected SSH exec or PTY request")

    def paste(self, channel, command, pty_requested):
        # These two PTYs only compare bytes. A device-provided path never
        # reaches a shell or the filesystem, even if the Android test fails.
        channel.settimeout(30)
        if not pty_requested:
            if not command or "NOVA_EXEC_V1" not in command or "/fixture/herdr" not in command:
                raise RuntimeError("Unexpected upload fixture discovery")
            channel.sendall(b'\x1eNOVA_EXEC_V1\x1f/fixture/herdr\x1eNOVA_SESSIONS_V1\x1f'
                            b'{"sessions":[{"name":"upload-test","running":true}]}')
            return 0
        if command is not None:
            if shlex.split(command) != ["exec", "/fixture/herdr", "--session", "upload-test", "client"]:
                raise RuntimeError("Unexpected upload fixture attachment")
            # Keep both ends far enough apart that local Find has to scroll.
            # The exact next PTY bytes also prove the query stayed on the device.
            channel.sendall(b"milestone first\r\n" + b"build output\r\n" * 110 +
                            b"milestone last\r\n\x1b]8;;https://fixture.invalid/ssh\x07NOVA_CLIENT\x1b]8;;\x07\r\n")
            expect(channel, b"\x02q")
            if self.server.receipts != ["file"]:
                raise RuntimeError("Client detached before its SFTP receipt")
            return 0

        # Explicit markers before both paste gestures detect an unsolicited URI,
        # path, duplicate paste or trailing Enter without a timing-based check.
        channel.sendall(b"NOVA_PLAIN\r\n")
        expect_document_paste(channel, self.server, ["file", "file"])
        channel.sendall(b"\x1b[?2004hNOVA_FILE_DONE\r\n")
        expect(channel, b"I")
        if self.server.receipts != ["file", "file", "image"]:
            raise RuntimeError("Missing plain shell image receipt")
        channel.sendall(b"NOVA_IMAGE_READY\r\n")
        expect(channel, b"\x1b[200~" + self.server.upload_paths[2].encode() + b"\x1b[201~")
        channel.sendall(b"NOVA_IMAGE_DONE\r\n")
        expect(channel, b"\x1b[200~ordinary text\x1b[201~")
        channel.sendall(b"NOVA_TEXT_DONE\r\n")
        expect(channel, b"exit\r")
        self.server.paste_done.set()
        return 0


class Server(socketserver.ThreadingTCPServer):
    daemon_threads = True

    def handle_error(self, request, client_address):
        self.failed.set()
        super().handle_error(request, client_address)


def main():
    parser = argparse.ArgumentParser()
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--serial")
    mode.add_argument("--host", action="store_true", help="exercise the native probe without an Android device")
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--herdr", help="also exercise a real Herdr 0.9.5 client (requires pexpect)")
    parser.add_argument("--flavor", choices=("community", "play"), default="community")
    args = parser.parse_args()
    if args.host and args.herdr:
        parser.error("--herdr is only used with --serial")
    adb = [args.adb, "-s", args.serial]
    package = "cc.galaxnet.novascale.community.debug" if args.flavor == "community" else "cc.galaxnet.novascale.debug"
    logging.getLogger("paramiko").setLevel(logging.CRITICAL)
    with tempfile.TemporaryDirectory(prefix="nova-shell-") as root, Server(("127.0.0.1", 0), Handler) as server:
        server.failed = threading.Event()
        server.host_checks = args.host
        server.host_finished = threading.Event()
        server.probes = 0
        server.missing = threading.Event()
        server.bridge_denied = threading.Event()
        server.bridge_closed = threading.Event()
        server.lock = threading.Lock()
        server.recovery_dials = 0
        server.paste_dials = {"paste": 0, "paste-tmux": 0, "share": 0}
        server.paste_done = threading.Event()
        server.share_done = threading.Event()
        server.receipts = []
        server.upload_paths = []
        server.upload_rekeys = []
        server.key = paramiko.RSAKey.generate(2048)
        fingerprint = "SHA256:" + base64.b64encode(hashlib.sha256(server.key.asbytes()).digest()).decode().rstrip("=")
        server.herdr = IsolatedHerdr(root, args.herdr) if args.herdr else None
        server.tmux = IsolatedTmux(root)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        port = None
        try:
            if args.host:
                env = dict(os.environ, NOVA_SHELL_TEST_PORT=str(server.server_address[1]),
                           NOVA_SHELL_TEST_KEY=fingerprint)
                subprocess.run(["cargo", "test", "--locked", "--offline", "--lib",
                                "shell_health::tests::isolated_ssh", "--", "--ignored", "--exact"],
                               env=env, cwd=Path(__file__).resolve().parents[1] / "native" / "nova-core-rust",
                               check=True, timeout=300)
                if (not server.host_finished.wait(4) or server.failed.is_set() or server.probes != 5
                        or not server.bridge_denied.is_set()):
                    raise SystemExit("Isolated transport probe fixture failed")
                print("PASS: denied Herdr API channel, SSH transport replies, cancellation and bounded loss without PTY input.")
                return
            if server.herdr:
                server.herdr.detach(initial=True)
            port = subprocess.check_output(adb + ["reverse", "tcp:0", f"tcp:{server.server_address[1]}"],
                                           text=True, timeout=10).strip()
            if not port.isdecimal():
                raise RuntimeError("adb did not allocate a reverse port")
            command = adb + ["shell", "am", "instrument", "-w", "-e", "suite", "ssh-shell",
                             "-e", "sshPort", port, "-e", "sshFingerprint", fingerprint,
                             "-e", "herdrSession", server.herdr.name if server.herdr else "dev",
                             f"{package}.test/cc.galaxnet.novascale.browser.ProxyInstrumentation"]
            result = subprocess.run(command, text=True, stdout=subprocess.PIPE, timeout=195)
            print(result.stdout, end="")
            if result.returncode or "PASS: SSH shell" not in result.stdout or server.failed.is_set() or not server.missing.is_set():
                raise SystemExit("SSH shell instrumentation failed")
            if server.recovery_dials != 2:
                raise SystemExit(f"Expected exactly two lifecycle connections, saw {server.recovery_dials}")
            if server.probes != 5:
                raise SystemExit(f"Expected exactly five SSH probes, saw {server.probes}")
            if not server.bridge_closed.is_set():
                raise SystemExit("Missing Herdr status subscription teardown")
            if (not server.paste_done.is_set() or not server.share_done.is_set()
                    or server.paste_dials != {"paste": 4, "paste-tmux": 2, "share": 2}
                    or server.receipts != ["file", "file", "image", "file", "file"]
                    or len(set(server.upload_paths)) != 5):
                raise SystemExit("Expected five isolated SFTP uploads and an exact SSH paste transcript")
            if server.upload_rekeys != server.upload_paths:
                raise SystemExit("Expected an independent SSH rekey during each upload")
            print("PASS: SSH, tmux and legacy Herdr uploads with rekeys, explicit direct and copied-path paste.")
            print("PASS: external share sender, text rejection, attachment review and explicit SSH path paste.")
            print("PASS: requested SSH focus, Herdr status evidence, deduplication and detach.")
            print("PASS: OSC titles, per-event previews and command progress across SSH.")
            print("PASS: healthy tmux retained across long returns and handover, one replacement on timeout, plain shell retained.")
            if server.herdr:
                print("PASS: legacy Herdr inventory, client detach and remote server retention.")
        finally:
            if port and port.isdecimal():
                subprocess.run(adb + ["reverse", "--remove", f"tcp:{port}"], check=False)
            server.shutdown()
            server.tmux.close()
            if server.herdr:
                server.herdr.close()


if __name__ == "__main__":
    main()
