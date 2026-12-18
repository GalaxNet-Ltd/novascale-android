#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Exercise Herdr Core through Android JNI and an ephemeral loopback SSH host.

Requires Paramiko and hc, plus Cargo for --host or installed debug app and
instrumentation APKs for --serial. Only a private Core socket, allowlisted
shell inputs and a disposable SSH login are used. The device's discovery and exec strings are never run on the host.
"""
import argparse
import base64
from contextlib import contextmanager
import hashlib
import json
import logging
import os
from pathlib import Path
import queue
import re
import secrets
import select
import shlex
import socketserver
import struct
import subprocess
import tempfile
import threading
import zlib

import paramiko
from paramiko.common import MSG_CHANNEL_REQUEST


INPUTS = (b"v=713; printf 'NOVA_CORE_%s\\n' $v; stty size\r",
          b"printf 'NOVA_CORE_RETAINED_%s\\n' $v\r",
          b"sh -c 'sleep 1; printf \"\\033]7501;state=working:id=build\\007"
          b"\\033]7501;state=blocked:id=build:kind=permission\\007\"; read fixture'\r")
UPLOAD = dict(terminal="t2", name="fixture.txt", data=base64.b64encode(b"private fixture\n").decode())
PICKER_UPLOAD = dict(terminal="t3", name="document.txt", data=base64.b64encode(b"picker fixture\n").decode())
SHARE_UPLOAD = dict(terminal="t3", name="fixture data.bin", data=base64.b64encode(bytes(range(256))).decode())
COMPLETION = (b"printf '\\033]7501;state=working\\007'; sleep 1; "
              b"printf '\\033]7501;state=done\\007\\033]7501;state=done\\007'; sleep 1\r")
RETAINED_LINK = b"printf '\\033]8;;https://fixture.invalid/core\\007NOVA_CORE_RETAINED_%s\\033]8;;\\007\\n' $v\r"
PROGRESS = b"for i in 1 2 3; do printf '\\033]2;Build-%s\\007step %s\\n' $i $i; sleep 0.25; done\r"
ANDROID_INPUTS = (INPUTS[0], COMPLETION, INPUTS[2], RETAINED_LINK, PROGRESS, INPUTS[2])
CLIPBOARD_NAME = re.compile(r"clipboard-[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}\.png")


def clipboard_png(params):
    """Accept one translucent red pixel. Android PNG compressors can differ in filtering and compression."""
    if (params.keys() != {"terminal", "name", "data"} or params["terminal"] != "t3"
            or not isinstance(params["name"], str) or not CLIPBOARD_NAME.fullmatch(params["name"])
            or not isinstance(params["data"], str) or len(params["data"]) > 512):
        return None
    try:
        png = base64.b64decode(params["data"], validate=True)
        if not png.startswith(b"\x89PNG\r\n\x1a\n"):
            return None
        chunks = []
        start = 8
        while start < len(png):
            size, kind = struct.unpack_from(">I4s", png, start)
            end = start + 8 + size
            if end + 4 > len(png) or zlib.crc32(png[start + 4:end]) != struct.unpack_from(">I", png, end)[0]:
                return None
            chunks.append((kind, png[start + 8:end]))
            start = end + 4
        if (len(chunks) < 3 or chunks[0] != (b"IHDR", struct.pack(">IIBBBBB", 1, 1, 8, 6, 0, 0, 0))
                or chunks[-2][0] != b"IDAT" or chunks[-1] != (b"IEND", b"")):
            return None
        metadata = {b"sBIT": b"\x08" * 4, b"sRGB": b"\x00"}
        for kind, contents in chunks[1:-2]:
            if metadata.pop(kind, None) != contents:
                return None
        decoder = zlib.decompressobj()
        row = decoder.decompress(chunks[-2][1], 6)
        # Every PNG predictor for the first pixel of the first row is zero.
        if decoder.eof and not decoder.unused_data and len(row) == 5 and row[0] <= 4 and row[1:] == b"\xff\x00\x00\x80":
            return png
    except (ValueError, struct.error, zlib.error):
        pass
    return None


class IsolatedCore:
    def __init__(self, hc, root):
        self.hc = hc
        self.socket = root / "core.sock"
        env = dict(HOME=str(root), TMPDIR=str(root), SHELL="/bin/sh", PATH="/usr/bin:/bin",
                   LANG="C.UTF-8", HC_SOCKET=str(self.socket))
        for name in ("CONFIG_HOME", "CACHE_HOME", "DATA_HOME", "STATE_HOME", "RUNTIME_DIR"):
            directory = root / name
            directory.mkdir(mode=0o700)
            env["XDG_" + name] = str(directory)
        config = root / "CONFIG_HOME" / "herdr-core"
        config.mkdir()
        (config / "config.toml").write_text('notes = false\nshell = ["/bin/sh"]\n')
        self.options = dict(cwd=root, env=env)
        self.created = 0
        self.uploaded = False
        self.picker_uploaded = False
        self.share_uploaded = False
        self.clipboard_upload = None
        self.paste_state = 0
        self.input_count = 0
        self.peer_id = None
        self.peer_uploaded = False
        self.cancel_requested = threading.Event()
        self.lock = threading.Lock()

    def stop(self):
        if self.socket.is_socket() and not self.socket.is_symlink():
            subprocess.run([self.hc, "server", "stop"], timeout=10, check=True,
                           stdout=subprocess.DEVNULL, **self.options)

    def setup_call(self, method, params):
        # Fixture setup only. No commands here come from the app or from SSH.
        with subprocess.Popen([self.hc, "connect", "--session", "default"], stdin=subprocess.PIPE,
                              stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, **self.options) as client:
            try:
                request = dict(jsonrpc="2.0", id=1, method=method, params=params)
                client.stdin.write(json.dumps(request).encode() + b"\n")
                client.stdin.flush()
                if not select.select([client.stdout], [], [], 10)[0]:
                    raise RuntimeError("Core fixture setup timed out")
                return json.loads(client.stdout.readline())["result"]
            finally:
                client.kill()

    def register(self, peer):
        # Exercise relay identity against a second private server over local
        # pipes. This wrapper ignores any shell command appended by hc.
        relay = self.options["cwd"] / "relay"
        command = ["env", "-i", *[f"{k}={v}" for k, v in peer.options["env"].items()],
                   str(peer.hc), "connect", "--session", "default"]
        relay.write_text("#!/bin/sh\ncd " + shlex.quote(str(peer.options["cwd"])) +
                         " || exit 1\nexec " + shlex.join(command) + "\n")
        relay.chmod(0o700)
        peer.setup_call("terminal.run", {})
        block = {"type": "block", "content": {"terminal": "t1"}}
        layout = {"spaces": [{"id": "lab", "name": "Lab", "tabs": [{"root": block}]}]}
        peer.setup_call("doc.set", {"name": "herdr-app", "value": layout, "version": 0})
        self.peer_id = self.setup_call("machine.add", {"name": "peer", "via": str(relay)})["id"]

    def check_frame(self, target, kind, body):
        if target:
            if kind in (1, 2, 3, 4, 5) or (self.peer_id and kind == 0 and body in INPUTS):
                return
            if kind == 0 and not self.peer_id:
                with self.lock:
                    # Allow one paste of the exact new file and Ctrl+U to clear it.
                    # Never forward an arbitrary path, duplicate paste, or trailing Enter.
                    if self.input_count == len(ANDROID_INPUTS) - 1 and self.clipboard_upload:
                        if self.paste_state == 0:
                            files = list(self.options["cwd"].rglob(self.clipboard_upload[0]))
                            if len(files) == 1 and files[0].parent.name == "t3":
                                path = os.fsencode(files[0])
                                if body in (path, b"\x1b[200~" + path + b"\x1b[201~"):
                                    self.paste_state = 1
                                    return
                        elif self.paste_state == 1 and body == b"\x15":
                            self.paste_state = 2
                            return
                    if (self.input_count < len(ANDROID_INPUTS) and body == ANDROID_INPUTS[self.input_count]
                            and (self.input_count < len(ANDROID_INPUTS) - 1 or self.paste_state == 2)):
                        self.input_count += 1
                        return
            raise RuntimeError("Unexpected terminal input or frame kind")
        request = json.loads(body)
        method, params = request["method"], request["params"]
        if kind == 0:
            if method in ("events.subscribe", "server.status", "machine.list") and params == {}:
                if method == "server.status" and self.peer_id and not self.cancel_requested.wait(timeout=8):
                    raise RuntimeError("Upload did not reach the separate transfer channel")
                return
            if (self.peer_id and method == "terminal.put" and not self.cancel_requested.is_set()
                    and params == dict(UPLOAD, terminal="t1", name="cancel.txt")):
                # Swallow one request to exercise cancellation with an unknown
                # outcome. The main viewer still answers a health check.
                self.cancel_requested.set()
                return False
            if method == "doc.get" and params == {"name": "herdr-app"}:
                return
            targets = ["t1", "t2", "t3"]
            if self.peer_id:
                targets.append(f"{self.peer_id}/t1")
                if method == "doc.get" and params == {"name": "herdr-app", "on": self.peer_id}:
                    return
            if (method == "terminal.attach" and params.get("terminal") in targets
                    and params.get("history") == 200
                    and params.keys() <= {"terminal", "cols", "rows", "display", "history"}):
                return
            with self.lock:
                if method == "terminal.put" and params == UPLOAD and not self.uploaded:
                    self.uploaded = True
                    return
                if method == "terminal.put" and params == PICKER_UPLOAD and not self.picker_uploaded:
                    self.picker_uploaded = True
                    return
                if method == "terminal.put" and params == SHARE_UPLOAD and not self.share_uploaded and not self.peer_id:
                    self.share_uploaded = True
                    return
                if method == "terminal.put" and not self.peer_id and self.picker_uploaded and self.clipboard_upload is None:
                    png = clipboard_png(params)
                    if png is not None:
                        self.clipboard_upload = (params["name"], png)
                        return
                if (self.peer_id and method == "terminal.put" and not self.peer_uploaded
                        and params == dict(UPLOAD, terminal=f"{self.peer_id}/t1")):
                    self.peer_uploaded = True
                    return
                shells = ({}, {"name": "second", "cwd": "/"}, {})
                if method == "terminal.run" and self.created < len(shells) and params == shells[self.created]:
                    self.created += 1
                    return
        raise RuntimeError("Unexpected or duplicate Core request")

    def bridge(self, channel):
        channel.sendall(b"\x1eNOVA_HERDR_BRIDGE_V1\x1f")
        with channel.makefile("rb") as stream:
            line = stream.readline(4096)
            hello = json.loads(line)
            if (not line.endswith(b"\n") or hello["method"] != "hello"
                    or hello["params"].get("framed") is not True
                    or not hello["params"].keys() <= {"generation", "features", "framed"}):
                raise RuntimeError("Expected framed hello")
            with subprocess.Popen([self.hc, "connect", "--session", "default"], stdin=subprocess.PIPE,
                                  stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, **self.options) as client:
                def forward():
                    try:
                        while data := client.stdout.read1(32768):
                            channel.sendall(data)
                        channel.close()
                    except (OSError, EOFError, paramiko.SSHException):
                        pass  # The Android session was closed.

                output = threading.Thread(target=forward, daemon=True)
                output.start()
                try:
                    client.stdin.write(line)
                    client.stdin.flush()
                    while header := stream.read(9):
                        target, kind, size = struct.unpack("<IBI", header)
                        if size > 65536:
                            raise RuntimeError("Oversized client frame")
                        body = stream.read(size)
                        if len(body) != size:
                            raise RuntimeError("Incomplete client frame")
                        if self.check_frame(target, kind, body) is False:
                            continue
                        client.stdin.write(header + body)
                        client.stdin.flush()
                finally:
                    client.kill()
                    output.join(timeout=2)


class CoreSsh(paramiko.ServerInterface):
    def __init__(self, server):
        self.server = server
        self.pending = {}
        self.commands = queue.Queue()
        self.discovered = False

    def check_auth_password(self, username, password):
        if username == "fixture" and secrets.compare_digest(password, self.server.password):
            return paramiko.AUTH_SUCCESSFUL
        return paramiko.AUTH_FAILED

    def check_channel_request(self, kind, chanid):
        return paramiko.OPEN_SUCCEEDED if kind == "session" else paramiko.OPEN_FAILED_ADMINISTRATIVELY_PROHIBITED

    def check_channel_pty_request(self, *args):
        self.server.failed.set()
        return False

    def check_channel_exec_request(self, channel, command):
        executable = self.server.executable
        if not self.discovered and b"NOVA_CORE_EXEC_V1" in command and executable in command:
            self.discovered = True
            self.pending[channel] = "discover"
        elif self.discovered and command == self.server.connect:
            self.pending[channel] = "bridge"
        else:
            self.server.failed.set()
            return False
        return True

    def install(self, transport):
        # Send data only once Paramiko has acknowledged the exec request.
        handlers = transport._channel_handler_table.copy()
        original = handlers[MSG_CHANNEL_REQUEST]

        def dispatch(channel, message):
            original(channel, message)
            if channel in self.pending:
                self.commands.put((channel, self.pending.pop(channel)))

        handlers[MSG_CHANNEL_REQUEST] = dispatch
        transport._channel_handler_table = handlers


class Handler(socketserver.BaseRequestHandler):
    def handle(self):
        fixture = CoreSsh(self.server)
        with paramiko.Transport(self.request) as transport:
            transport.use_compression()
            transport.add_server_key(self.server.key)
            fixture.install(transport)
            try:
                transport.start_server(server=fixture)
            except (EOFError, OSError, paramiko.SSHException):
                return  # The host-key mismatch check disconnects during key exchange.
            while transport.is_active() and not self.server.stopping.is_set():
                try:
                    channel, command = fixture.commands.get(timeout=0.2)
                except queue.Empty:
                    continue
                channel.settimeout(25)
                if command == "bridge":
                    # The independent upload exec shares the authenticated SSH
                    # transport. Neither bridge can block acceptance of the other.
                    threading.Thread(target=self.serve_bridge, args=(channel,), daemon=True).start()
                    continue
                channel.sendall(b"\x1eNOVA_CORE_EXEC_V1\x1f" + self.server.executable)
                channel.send_exit_status(0)
                channel.close()

    def serve_bridge(self, channel):
        try:
            self.server.core.bridge(channel)
        except (EOFError, OSError, paramiko.SSHException):
            pass  # Session teardown can interrupt a pending channel read.
        except Exception:
            self.server.failed.set()
            raise
        finally:
            channel.close()


class Server(socketserver.ThreadingTCPServer):
    def handle_error(self, request, client_address):
        self.failed.set()
        super().handle_error(request, client_address)


@contextmanager
def fixture(hc, with_peer=False):
    with tempfile.TemporaryDirectory(prefix="nova-hc-", dir="/tmp") as root:
        core = IsolatedCore(hc.expanduser().absolute(), Path(root))
        peer = None
        try:
            if with_peer:
                directory = Path(root) / "peer"
                directory.mkdir(mode=0o700)
                peer = IsolatedCore(core.hc, directory)
                core.register(peer)
            with Server(("127.0.0.1", 0), Handler) as server:
                server.core = core
                server.key = paramiko.RSAKey.generate(2048)
                server.failed = threading.Event()
                server.stopping = threading.Event()
                server.password = secrets.token_hex(16)
                server.executable = f"/fixture/{server.password}/hc".encode()
                server.connect = (br"printf '\036NOVA_HERDR_BRIDGE_V1\037'; exec '" + server.executable +
                                  b"' connect --session default")
                threading.Thread(target=server.serve_forever, daemon=True).start()
                try:
                    yield server
                finally:
                    server.stopping.set()
                    server.shutdown()
        finally:
            try:
                core.stop()
            finally:
                if peer:
                    peer.stop()


def main():
    parser = argparse.ArgumentParser()
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--serial")
    mode.add_argument("--host", action="store_true", help="run the isolated Rust transport test")
    parser.add_argument("--hc", type=Path, required=True)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--flavor", choices=("community", "play"), default="community")
    args = parser.parse_args()
    if not args.hc.expanduser().is_file():
        parser.error("--hc must name the hc executable")
    if args.host:
        with fixture(args.hc, with_peer=True) as server:
            fingerprint = "SHA256:" + base64.b64encode(hashlib.sha256(server.key.asbytes()).digest()).decode().rstrip("=")
            env = dict(os.environ, NOVA_TEST_CORE_PORT=str(server.server_address[1]),
                       NOVA_TEST_CORE_TOKEN=server.password, NOVA_TEST_CORE_KEY=fingerprint)
            subprocess.run(["cargo", "test", "--locked", "--offline", "--lib", "herdr_core::tests::isolated_core_ssh",
                            "--", "--ignored", "--exact"], env=env, check=True, timeout=300,
                           cwd=Path(__file__).resolve().parents[1] / "native" / "nova-core-rust")
        if server.failed.is_set() or server.core.created != 2 or not server.core.uploaded or not server.core.peer_uploaded:
            raise SystemExit("Herdr Core host fixture failed")
        return
    adb = [args.adb, "-s", args.serial]
    package = "cc.galaxnet.novascale.community.debug" if args.flavor == "community" else "cc.galaxnet.novascale.debug"
    logging.getLogger("paramiko").setLevel(logging.CRITICAL)
    with fixture(args.hc) as server:
        fingerprint = "SHA256:" + base64.b64encode(hashlib.sha256(server.key.asbytes()).digest()).decode().rstrip("=")
        port = subprocess.check_output(adb + ["reverse", "tcp:0", f"tcp:{server.server_address[1]}"],
                                       text=True, timeout=10).strip()
        if not port.isdecimal():
            raise RuntimeError("adb did not allocate a reverse port")
        try:
            command = adb + ["shell", "am", "instrument", "-w", "-e", "suite", "herdr-core",
                             "-e", "sshPort", port, "-e", "sshFingerprint", fingerprint,
                             "-e", "herdrExecutable", server.executable.decode(),
                             f"{package}.test/cc.galaxnet.novascale.browser.ProxyInstrumentation"]
            result = subprocess.run(command, text=True, stdout=subprocess.PIPE, timeout=120)
            print(result.stdout.replace(server.password, "[redacted]"), end="")
        finally:
            subprocess.run(adb + ["reverse", "--remove", f"tcp:{port}"], check=False, timeout=10)
        # Verify the actual file written by hc before its private state directory is removed.
        if server.core.clipboard_upload is None:
            raise SystemExit("Missing Herdr Core clipboard image")
        name, png = server.core.clipboard_upload
        files = list(server.core.options["cwd"].rglob(name))
        if len(files) != 1 or files[0].parent.name != "t3" or files[0].read_bytes() != png:
            raise SystemExit("Herdr Core clipboard image failed storage verification")
        shared = [p for p in files[0].parent.iterdir() if p.is_file() and p.stat().st_size == 256
                  and p.read_bytes() == bytes(range(256))]
        if not server.core.share_uploaded or len(shared) != 1:
            raise SystemExit("Herdr Core incoming file failed storage verification")
    if (result.returncode or "PASS: Herdr Core" not in result.stdout or server.failed.is_set()
            or server.core.input_count != len(ANDROID_INPUTS) or server.core.paste_state != 2
            or server.core.created != 3 or not server.core.uploaded or not server.core.picker_uploaded):
        raise SystemExit("Herdr Core instrumentation failed")


if __name__ == "__main__":
    main()
