#!/usr/bin/env python3
# Copyright (C) 2026 NovaScale contributors
# SPDX-License-Identifier: Apache-2.0
"""Exercise Android's native desktop viewer against one disposable localhost fixture.

Requires adb, FFmpeg with libvpx, a disposable Android target, and installed
debug app and androidTest APKs. The host uses generated pictures and
synthetic logins. It never opens a desktop, executes input, or logs packets.
"""
import argparse
import hashlib
import hmac
import secrets
import select
import socket
import struct
import subprocess
import threading
import time


def integer(n):
    out = bytearray()
    while n >= 128:
        out.append(n & 127 | 128)
        n >>= 7
    out.append(n)
    return bytes(out)


def field(number, value):
    if isinstance(value, int):
        return integer(number << 3) + integer(value)
    return integer(number << 3 | 2) + integer(len(value)) + value


def read_fields(payload):
    def varint():
        nonlocal pos
        n = 0
        for shift in range(0, 70, 7):
            byte = payload[pos]
            pos += 1
            n |= (byte & 127) << shift
            if not byte & 128:
                return n
        raise RuntimeError("invalid number")

    pos = 0
    values = {}
    while pos < len(payload):
        key = varint()
        if key & 7 == 2:
            length = varint()
            if pos + length > len(payload):
                raise RuntimeError("invalid field")
            value = payload[pos:pos + length]
            pos += length
        elif key & 7 == 0:
            value = varint()
        else:
            raise RuntimeError("unexpected wire type")
        values[key >> 3] = value
    return values


def packet(payload):
    size = len(payload)
    width = max(1, ((size << 2).bit_length() + 7) // 8)
    return ((size << 2) | (width - 1)).to_bytes(width, "little") + payload


def recv(sock):
    def take(size):
        data = bytearray()
        while len(data) < size:
            chunk = sock.recv(size - len(data))
            if not chunk:
                raise EOFError
            data.extend(chunk)
        return bytes(data)

    first = take(1)
    size = int.from_bytes(first + take(first[0] & 3), "little") >> 2
    if size > 8192:
        raise RuntimeError("oversize fixture message")
    return read_fields(take(size))


def vp8_keyframe(source="testsrc2=size=320x240:rate=1"):
    ivf = subprocess.check_output([
        "ffmpeg", "-nostdin", "-loglevel", "error", "-f", "lavfi",
        "-i", source, "-frames:v", "1",
        "-c:v", "libvpx", "-threads", "1", "-f", "ivf", "-",
    ], timeout=20)
    if ivf[:4] != b"DKIF" or ivf[8:12] != b"VP80" or len(ivf) != struct.unpack_from("<I", ivf, 32)[0] + 44:
        raise RuntimeError("expected one VP8 frame")
    return ivf[44:]


def permission(enabled):
    # Keyboard is permission zero, omitted by proto3 when false.
    return packet(field(19, field(6, field(2, 1) if enabled else b"")))


def picture(frame, pts, display=0):
    unit = field(1, frame) + field(2, 1) + field(3, pts)
    return packet(field(6, field(12, field(1, unit)) + (field(14, display) if display else b"")))


def login(conn, password):
    salt, nonce = [secrets.token_hex(8).encode() for _ in range(2)]
    challenge = packet(field(9, field(1, salt) + field(2, nonce)))
    conn.sendall(challenge[:2])
    conn.sendall(challenge[2:])
    request = read_fields(recv(conn)[7])
    proof = hashlib.sha256(hashlib.sha256(password + salt).digest() + nonce).digest()
    if not hmac.compare_digest(proof, request[2]):
        raise RuntimeError("unexpected challenge response")
    options = read_fields(request[6])
    if (options.get(7), options.get(8), options.get(9), request.get(9), read_fields(options[10]).get(5)) != (2, 2, 1, 1, 1):
        raise RuntimeError("expected VP8 with video acknowledgments and private options")
    if password == b"wrong":
        conn.sendall(packet(field(8, field(1, b"Wrong Password"))))
        return
    if not password:
        conn.sendall(packet(field(8, field(1, b"No Password Access"))))
        time.sleep(0.2)
        conn.sendall(permission(False))
    display = field(3, 320) + field(4, 240) + field(5, b"Test display")
    peer = field(3, b"Windows") + field(4, display)
    if password == b"monitors":
        # A monitor left of the primary, and a third monitor that never presents.
        peer += field(4, field(1, 767) + field(3, 384) + field(4, 256))
        peer += field(4, field(1, 640) + field(3, 1280) + field(4, 720))
    conn.sendall(packet(field(8, field(2, peer))))
    conn.sendall(packet(field(5, field(1, 1955) + field(3, 37))))


def exchange(conn, frame, approval):
    stage = "view" if approval else "click"
    masks = []
    begin = until = time.monotonic()
    video_ack = heartbeat = paused = False
    try:
        while time.monotonic() - begin < 25:
            now = time.monotonic()
            if stage == "blocked" and now - begin >= 5:
                stage, begin, until = "text", now, now
                conn.sendall(permission(True))
            if not paused and now >= until:
                conn.sendall(picture(frame, int(now * 1000)))
                until = now + 0.25
            if not select.select([conn], [], [], 0.04)[0]:
                continue
            message = recv(conn)
            if 19 in message:
                misc = read_fields(message[19])
                video_ack |= misc.get(12) == 1
                if misc.get(10):
                    until = now
            elif 5 in message:
                heartbeat |= read_fields(message[5]).get(1) == 1955
            elif 10 in message and stage == "click":
                mouse = read_fields(message[10])
                if mouse.get(2) != 320 or mouse.get(3) != 240:
                    raise RuntimeError("expected center of fixture display")
                masks.append(mouse.get(1, 0))
                if len(masks) == 3:
                    if masks != [0, 9, 10]:
                        raise RuntimeError("expected move, left down, left up")
                    stage, begin, until = "blocked", now, now
                    conn.sendall(permission(False))
            elif 15 in message and stage == "view":
                if read_fields(message[15]).get(6) != b"pause-frames":
                    raise RuntimeError("unexpected text from inactive input")
                paused = True
            elif 15 in message and stage == "text":
                key = read_fields(message[15])
                if key.get(2) != 1 or key.get(6) != b"fixture":
                    raise RuntimeError("unexpected IME text")
                stage, begin, until = "done", now, now
                conn.sendall(permission(False))
            else:
                raise RuntimeError("unexpected input or command during " + stage)
    except (EOFError, BrokenPipeError, ConnectionResetError):
        if stage in ("done", "view") and heartbeat and video_ack:
            return
        raise RuntimeError("disconnected during " + stage) from None
    raise RuntimeError("timed out in " + stage)


def monitors(conn, frame, blue):
    """A static second monitor sends one keyframe. The third only sends stale video."""
    steps = [1, 2, 1, 0]  # Switch, failed switch, automatic rollback, switch back.
    current = 0
    pending = None
    keys = []
    clicks = []
    start = send_at = time.monotonic()
    try:
        while time.monotonic() - start < 60:
            now = time.monotonic()
            if now >= send_at:
                conn.sendall(picture(blue if current == 1 else frame, int(now * 1000), current))
                send_at = float("inf") if current == 1 else now + .25
            if not select.select([conn], [], [], .04)[0]:
                continue
            message = recv(conn)
            if 5 in message:
                continue
            if 19 in message:
                misc = read_fields(message[19])
                if 5 in misc:
                    pending = read_fields(misc[5]).get(1, 0)
                    if not steps or pending != steps[0]:
                        raise RuntimeError("unexpected display selection")
                elif 30 in misc:
                    capture = read_fields(misc[30]).get(3)
                    if pending is None or capture != bytes([pending]):
                        raise RuntimeError("capture did not follow the selected display")
                    # Queue a late frame from the previous monitor before every transition.
                    conn.sendall(picture(blue if current == 1 else frame, int(now * 1000), current))
                    current, pending = steps.pop(0), None
                    send_at = float("inf") if current == 2 else now + .55
                    if current != 2:
                        dims = field(2, 767) + field(4, 384) + field(5, 256) if current else field(4, 320) + field(5, 240)
                        conn.sendall(packet(field(19, field(5, field(1, current) + dims))))
                elif 31 in misc:
                    if misc[31] != current:
                        raise RuntimeError("refresh targeted the wrong display")
                elif misc.get(10) and current:
                    raise RuntimeError("global refresh during monitor switch")
                continue
            if current != 1 or send_at != float("inf"):
                raise RuntimeError("input during display transition")
            if 10 in message:
                mouse = read_fields(message[10])
                # Signed coordinates are zigzag encoded. The second display is entirely at x < 0.
                if not (mouse.get(2, 0) & 1 and mouse[2] < 768 and 0 <= mouse.get(3, 0) < 512):
                    raise RuntimeError("mouse missed the negative-origin monitor")
                clicks.append(mouse.get(1, 0))
            elif 15 in message:
                key = read_fields(message[15])
                keys.append((key.get(3), key.get(8)))
            else:
                raise RuntimeError("unexpected monitor command")
    except (EOFError, BrokenPipeError, ConnectionResetError):
        if steps or clicks != [0, 9, 10] or keys != [(31, bytes([23])), (31, None)]:
            raise RuntimeError("incomplete switch, mouse click or Windows modifier sequence") from None
        return
    raise RuntimeError("timed out switching monitors")


def serve(listener, frame, failures):
    try:
        blue = vp8_keyframe("color=c=0x175ad8:size=384x256:rate=1")
        for password in (b"wrong", b"fixture", b"", b"monitors", b"viewer", b"viewer", b"once"):
            conn, _ = listener.accept()
            with conn:
                conn.settimeout(10)
                login(conn, password)
                if password == b"monitors":
                    monitors(conn, frame, blue)
                elif password != b"wrong":
                    exchange(conn, frame, password != b"fixture")
    except Exception as exc:
        # Do not include packet contents in failure reports.
        failures.append(str(exc) if isinstance(exc, RuntimeError) else type(exc).__name__)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--serial", required=True)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--flavor", choices=("community", "play"), default="community")
    args = parser.parse_args()
    adb = [args.adb, "-s", args.serial]
    package = "cc.galaxnet.novascale.community.debug" if args.flavor == "community" else "cc.galaxnet.novascale.debug"
    failures = []
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        listener.listen(3)
        listener.settimeout(55)
        worker = threading.Thread(target=serve, args=(listener, vp8_keyframe(), failures), daemon=True)
        worker.start()
        port = subprocess.check_output(adb + ["reverse", "tcp:0", f"tcp:{listener.getsockname()[1]}"],
                                       text=True, timeout=10).strip()
        if not port.isdecimal():
            raise RuntimeError("adb did not allocate a reverse port")
        try:
            command = adb + ["shell", "am", "instrument", "-w", "-e", "suite", "desktop",
                             "-e", "desktopPort", port,
                             f"{package}.test/cc.galaxnet.novascale.browser.ProxyInstrumentation"]
            result = subprocess.run(command, text=True, stdout=subprocess.PIPE, timeout=155)
            print(result.stdout, end="")
            worker.join(timeout=3)
        finally:
            subprocess.run(adb + ["reverse", "--remove", f"tcp:{port}"], check=False, timeout=10)
    if failures:
        raise SystemExit("Desktop host fixture failed: " + failures[0])
    if result.returncode or "PASS:" not in result.stdout or worker.is_alive():
        raise SystemExit("Desktop instrumentation failed")
    print("PASS: Direct IP proof, approval, VP8, heartbeat, permission gating, mouse, IME, desktop controls, monitor switching and rollback.")


if __name__ == "__main__":
    main()
