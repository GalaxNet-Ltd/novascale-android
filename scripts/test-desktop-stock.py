#!/usr/bin/env python3
# Copyright (C) 2026 NovaScale contributors
# SPDX-License-Identifier: Apache-2.0
"""Run the Android Direct IP test against a disposable stock host.

Requires Linux x86_64, unprivileged bubblewrap namespaces, Xvfb, xsetroot,
xdotool, GTK runtime libraries, bsdtar, ar, adb, a disposable Android test
device with debug APKs installed and the pinned .deb. No installation or
existing desktop session is used. See third_party/rdweb/README.md.
"""
import argparse
import hashlib
import os
from pathlib import Path
import secrets
import select
import shutil
import socket
import subprocess
import tempfile
import time

PACKAGE_SHA256 = "351ad84e10042e061170287ef5332c9fd8d2c8a41596441ea1fefbc452f4f26f"
LOOPBACK = "127.0.0.1"


def bridge(left, right):
    deadline = time.monotonic() + 45
    left.settimeout(5)
    right.settimeout(5)
    while time.monotonic() < deadline:
        for source in select.select([left, right], [], [], 1)[0]:
            try:
                data = source.recv(65536)
                if not data:
                    return
                (right if source is left else left).sendall(data)
            except (BrokenPipeError, ConnectionResetError):
                return
    raise RuntimeError("fixture bridge timed out")


def isolated_host(view_only):
    """Child inside bubblewrap. Its only connection to the test is a socketpair."""
    if (os.uname().nodename != "desktop-fixture" or os.environ.get("HOME") != "/home/test"
            or {name for _, name in socket.if_nameindex()} != {"lo"}
            or Path.cwd() != Path("/home/test") or not Path("/fixture/host/rustdesk").is_file()):
        raise RuntimeError("isolated desktop sandbox required")
    os.umask(0o077)
    channel = socket.socket(fileno=0)
    channel.settimeout(15)
    password = channel.recv(24, socket.MSG_WAITALL).decode("ascii")
    if len(password) != 24 or not all(c in "0123456789abcdef" for c in password):
        raise RuntimeError("missing synthetic fixture credential")
    quiet = dict(stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    subprocess.Popen(["Xvfb", ":91", "-screen", "0", "640x480x24", "-nolisten", "tcp"], **quiet)
    for _ in range(50):
        if subprocess.run(["xsetroot", "-solid", "#2c6bb7"], **quiet).returncode == 0:
            break
        time.sleep(0.1)
    else:
        raise RuntimeError("disposable X server failed to start")
    config = Path(".config/rustdesk")
    config.mkdir(parents=True)
    (config / "RustDesk.toml").write_text(
        f"id = '113403901'\npassword = '{password}'\nsalt = '{secrets.token_hex(4)}'\n")
    (config / "RustDesk2.toml").write_text(
        "[options]\ndirect-server = 'Y'\ndirect-access-port = '21118'\napprove-mode = 'password'\n"
        "verification-method = 'use-permanent-password'\nenable-audio = 'N'\n"
        "enable-clipboard = 'N'\nenable-file-transfer = 'N'\nenable-lan-discovery = 'N'\n"
        f"enable-keyboard = '{'N' if view_only else 'Y'}'\n")
    subprocess.Popen(["/fixture/host/rustdesk", "--server"], **quiet)
    for _ in range(100):
        try:
            host = socket.create_connection((LOOPBACK, 21118), timeout=1)
            break
        except ConnectionRefusedError:
            time.sleep(0.1)
    else:
        raise RuntimeError("stock host failed to start")
    with host:
        channel.sendall(b"Y")
        bridge(channel, host)
    position = subprocess.check_output(["xdotool", "getmouselocation", "--shell"], text=True)
    xy = dict(line.split("=", 1) for line in position.splitlines())
    if (int(xy["X"]), int(xy["Y"])) != ((320, 240) if view_only else (160, 120)):
        raise RuntimeError("unexpected pointer position on the isolated X server")


def prepare(root, deb, view_only):
    package = deb.read_bytes()
    if hashlib.sha256(package).hexdigest() != PACKAGE_SHA256:
        raise RuntimeError("expected the pinned stock RustDesk 1.5.5 x86_64 .deb")
    # Never invoke a package manager or maintainer scripts.
    (root / "package.deb").write_bytes(package)
    data = subprocess.check_output(["ar", "p", root / "package.deb", "data.tar.xz"])
    subprocess.run(["bsdtar", "-xf", "-", "-C", root, "./usr/share/rustdesk", "./usr/lib/rustdesk"],
                   input=data, check=True)
    files = root / "fixture"
    files.mkdir()
    (root / "usr/share/rustdesk").rename(files / "host")
    (root / "usr/lib/rustdesk").rename(files / "libs")
    shutil.copyfile(__file__, files / "stock.py")
    command = [
        "bwrap", "--unshare-all", "--unshare-net", "--unshare-pid", "--die-with-parent",
        "--new-session", "--clearenv", "--hostname", "desktop-fixture",
        "--symlink", "usr/bin", "/bin", "--symlink", "usr/lib", "/lib",
        "--symlink", "usr/lib64", "/lib64", "--ro-bind", files, "/fixture",
        "--proc", "/proc", "--dev", "/dev", "--tmpfs", "/dev/shm",
        "--tmpfs", "/tmp", "--tmpfs", "/run", "--dir", "/run/user/1000",
        "--tmpfs", "/var", "--dir", "/var/log", "--dir", "/var/cache",
        "--symlink", "/run", "/var/run", "--tmpfs", "/home", "--dir", "/home/test",
    ]
    for folder in ("/usr/bin", "/usr/lib", "/usr/lib64", "/usr/share", "/etc/fonts"):
        if Path(folder).is_dir():
            command += ["--ro-bind", folder, folder]
    for name, value in {
        "passwd": "test:x:1000:1000::/home/test:/bin/bash", "group": "test:x:1000:",
        "hosts": "127.0.0.1 localhost desktop-fixture", "nsswitch.conf": "hosts: files",
        "machine-id": secrets.token_hex(16),
    }.items():
        (root / name).write_text(value + "\n")
        command += ["--ro-bind", root / name, f"/etc/{name}"]
    for key, value in {
        "HOME": "/home/test", "USER": "test", "DISPLAY": ":91", "LANG": "C.UTF-8",
        "PATH": "/fixture/host:/usr/bin", "LD_LIBRARY_PATH": "/fixture/host/lib:/fixture/libs",
        "XDG_SESSION_TYPE": "x11", "XDG_RUNTIME_DIR": "/run/user/1000",
        "LIBGL_ALWAYS_SOFTWARE": "1", "NO_AT_BRIDGE": "1",
    }.items():
        command += ["--setenv", key, value]
    command += ["--chdir", "/home/test", "--", "python3", "-I", "/fixture/stock.py", "--isolated"]
    return command + (["--view-only"] if view_only else [])


def stop(process):
    if process.poll() is None:
        process.kill()
    process.wait(timeout=5)


def run(args, fixture):
    adb = [args.adb, "-s", args.serial]
    package = "cc.galaxnet.novascale" + (".community" if args.flavor == "community" else "") + ".debug"
    password = secrets.token_hex(12)
    with socket.socket() as listener:
        listener.bind((LOOPBACK, 0))
        listener.listen(1)
        listener.settimeout(20)
        port = subprocess.check_output(adb + ["reverse", "tcp:0", f"tcp:{listener.getsockname()[1]}"],
                                       timeout=10, text=True).strip()
        if not port.isdecimal():
            raise RuntimeError("adb did not allocate a reverse port")
        try:
            channel, child = socket.socketpair()
            with channel, child:
                host = subprocess.Popen(fixture, stdin=child, stdout=subprocess.DEVNULL)
                child.close()
                try:
                    channel.settimeout(20)
                    channel.sendall(password.encode("ascii"))
                    if channel.recv(1) != b"Y":
                        raise RuntimeError("desktop sandbox did not start")
                    # This is a fresh test-only credential for a single synthetic display.
                    command = adb + [
                        "shell", "am", "instrument", "-w", "-e", "suite", "desktop",
                        "-e", "stock", "true", "-e", "codec", args.codec,
                        "-e", "viewOnly", str(args.view_only).lower(), "-e", "fixture", password,
                        "-e", "desktopPort", port,
                        f"{package}.test/cc.galaxnet.novascale.browser.ProxyInstrumentation",
                    ]
                    test = subprocess.Popen(command, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
                    # TimeoutExpired reports Popen.args. Keep credentials out of diagnostics.
                    test.args = ["adb", "shell", "am", "instrument"]
                    try:
                        with listener.accept()[0] as client:
                            listener.close()
                            bridge(client, channel)
                        channel.close()
                        output, _ = test.communicate(timeout=10)
                        print(output.replace(password, "[redacted]"), end="")
                        if test.returncode or "PASS:" not in output or host.wait(timeout=10):
                            raise RuntimeError("stock desktop validation failed")
                    finally:
                        stop(test)
                finally:
                    stop(host)
        finally:
            subprocess.run(adb + ["reverse", "--remove", f"tcp:{port}"], check=False, timeout=10)
    print(f"PASS: Stock 1.5.5 {args.codec.upper()}, X11 pointer verification, view-only={args.view_only}.")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--isolated", action="store_true", help=argparse.SUPPRESS)
    parser.add_argument("--view-only", action="store_true")
    parser.add_argument("--deb", type=Path)
    parser.add_argument("--serial")
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--codec", choices=("vp8", "vp9"), default="vp9")
    parser.add_argument("--flavor", choices=("community", "play"), default="community")
    args = parser.parse_args()
    if args.isolated:
        return isolated_host(args.view_only)
    if not args.serial or not args.deb:
        parser.error("provide --serial and --deb")
    with tempfile.TemporaryDirectory() as tmp:
        run(args, prepare(Path(tmp), args.deb, args.view_only))


if __name__ == "__main__":
    main()
