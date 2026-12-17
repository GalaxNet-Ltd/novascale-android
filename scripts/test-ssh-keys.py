#!/usr/bin/env python3
# Copyright (C) 2026 NovaScale contributors. SPDX-License-Identifier: Apache-2.0
"""Local SSH key fixture. Does not launch a shell, access files or use real accounts."""

import argparse
import contextlib
import logging
import socketserver
import subprocess
import threading
import time

import paramiko


class EmptyDirectory(paramiko.SFTPServerInterface):
    def list_folder(self, path):
        return []


class Fixture(paramiko.ServerInterface):
    def __init__(self):
        self.shell = threading.Event()
        self.files = threading.Event()

    def get_allowed_auths(self, username):
        return "publickey"

    def check_auth_publickey(self, username, key):
        # The test sends the expected public fingerprint as its synthetic username.
        return paramiko.AUTH_SUCCESSFUL if username == key.fingerprint else paramiko.AUTH_FAILED

    def check_channel_request(self, kind, chanid):
        return paramiko.OPEN_SUCCEEDED if kind == "session" else paramiko.OPEN_FAILED_ADMINISTRATIVELY_PROHIBITED

    def check_channel_pty_request(self, channel, *args):
        return True

    def check_channel_shell_request(self, channel):
        self.shell.set()
        return True

    def check_channel_subsystem_request(self, channel, name):
        if name != "sftp":
            return False
        accepted = super().check_channel_subsystem_request(channel, name)
        if accepted:
            self.files.set()
        return accepted


class Handler(socketserver.BaseRequestHandler):
    def handle(self):
        with paramiko.Transport(self.request) as transport:
            transport.use_compression()
            transport.get_security_options().kex = (self.server.exchange,)
            transport.add_server_key(self.server.identity)
            transport.set_subsystem_handler("sftp", paramiko.SFTPServer, EmptyDirectory)
            fixture = Fixture()
            transport.start_server(server=fixture)
            channel = transport.accept(15)
            if channel is None:
                return
            while transport.is_active() and not fixture.shell.is_set() and not fixture.files.is_set():
                time.sleep(.01)
            if not transport.is_authenticated():
                return
            if fixture.shell.is_set():
                channel.settimeout(25)
                if channel.recv(1) != b"!":
                    return
            else:
                time.sleep(.3)
            transport.renegotiate_keys()
            self.server.compressions.append((transport.local_compression, transport.remote_compression))
            while transport.is_active() and not channel.closed:
                time.sleep(.05)


@contextlib.contextmanager
def serve(adb, identity, exchange, expected_compressions):
    with socketserver.ThreadingTCPServer(("127.0.0.1", 0), Handler) as server:
        server.daemon_threads = True
        server.identity = identity
        server.exchange = exchange
        server.compressions = []
        threading.Thread(target=server.serve_forever, daemon=True).start()
        # Two tcp:0 registrations can overwrite each other's destination in adb.
        port = str(server.server_address[1])
        subprocess.run(adb + ["reverse", "--no-rebind", f"tcp:{port}", f"tcp:{port}"],
                       check=True, timeout=10)
        try:
            yield port
            expected = [(name, name) for name in expected_compressions]
            if server.compressions != expected:
                raise RuntimeError(f"Unexpected compression after rekeys for {exchange}: {server.compressions}")
        finally:
            server.shutdown()
            subprocess.run(adb + ["reverse", "--remove", f"tcp:{port}"], timeout=10, check=False)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--serial", required=True)
    args = parser.parse_args()
    adb = [args.adb, "-s", args.serial]
    logging.getLogger("paramiko").setLevel(logging.CRITICAL)
    identity = paramiko.ECDSAKey.generate()
    hybrid = "mlkem768x25519-sha256"
    if hybrid not in paramiko.Transport._preferred_kex:
        raise SystemExit("Install a Paramiko build with ML-KEM support")
    delayed = "zlib@openssh.com"
    with (serve(adb, identity, hybrid, [delayed]) as shell,
          serve(adb, identity, "curve25519-sha256@libssh.org", [delayed, "none"]) as files):
        result = subprocess.run(adb + ["shell", "am", "instrument", "-w", "-e", "suite", "ssh-key-live",
            "-e", "sshPort", shell, "-e", "sshPort2", files, "-e", "sshFingerprint", identity.fingerprint,
            "cc.galaxnet.novascale.community.debug.test/cc.galaxnet.novascale.browser.ProxyInstrumentation"],
            text=True, stdout=subprocess.PIPE, timeout=100)
        print(result.stdout, end="")
        if result.returncode or "PASS: ssh-key-live" not in result.stdout:
            raise SystemExit("SSH key instrumentation failed")
    print("PASS: delayed compression, global opt-out on reconnect and isolated rekeys.")


if __name__ == "__main__":
    main()
