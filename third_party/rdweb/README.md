# Desktop session wire schema

NovaScale implements a Direct IP desktop viewer for RustDesk-compatible hosts.
The desktop message fields use the minimum subset of the [rdweb session
schema](https://github.com/bropines/rdweb/blob/6d67e8d89b82c03df60df1adfa5207a0d5802c25/proto/session.proto)
needed for authentication, display control, input and video. The rdweb
[authorship notice](https://github.com/bropines/rdweb/blob/6d67e8d89b82c03df60df1adfa5207a0d5802c25/NOTICE)
documents independent authorship for interoperability. RustDesk is a trademark
of its respective owners.

* Repository commit `6d67e8d89b82c03df60df1adfa5207a0d5802c25`
* `proto/session.proto` SHA-256 `bc9bbd51191f4837fd77173593f416b64b80704bc1905619ee81cc24d65b418d`
* `NOTICE` SHA-256 `74a7f5fd838d373d46d5295337b51be8bd94298db1af1809692e70c47f6e0d1b`
* [MIT license](LICENSE) SHA-256 `25cd2b5831a108d3fdbd7ce326804893ed480de22d251802e929e5afdac7ba05`

The Rust adapter under `native/nova-core-rust/src/desktop/` implements its
own bounded parser and encoder, TCP envelope, challenge response, capability
negotiation and input handling. There is no generation or fetching step.
The APK contains the license in the third-party notices. Neither the rdweb
application nor RustDesk application code ships in NovaScale.

## Interoperability checks

Run the Rust tests from `native/nova-core-rust` with
`cargo test --locked --lib desktop::`. To exercise Android, install the
community debug and matching androidTest APKs on a disposable device. From
the project root, use `python3 scripts/test-desktop.py --serial "$ANDROID_SERIAL"`
for the synthetic host. This requires adb and FFmpeg with libvpx.

The optional stock host check runs on x86_64 Linux with unprivileged
bubblewrap namespaces, a merged `/usr`, Python 3, ar, bsdtar, GTK runtime
libraries, Xvfb, xsetroot, xdotool and adb. Download
[`rustdesk-1.5.5-x86_64.deb`](https://github.com/rustdesk/rustdesk/releases/download/1.5.5/rustdesk-1.5.5-x86_64.deb)
from the [upstream release](https://github.com/rustdesk/rustdesk/releases/tag/1.5.5).
The script verifies SHA-256
`351ad84e10042e061170287ef5332c9fd8d2c8a41596441ea1fefbc452f4f26f`
before extracting the stock binary into a temporary directory.

```sh
python3 scripts/test-desktop-stock.py --serial "$ANDROID_SERIAL" --deb rustdesk-1.5.5-x86_64.deb --codec vp9
python3 scripts/test-desktop-stock.py --serial "$ANDROID_SERIAL" --deb rustdesk-1.5.5-x86_64.deb --codec vp8 --view-only
```

The test uses an empty 640×480 X display, a fresh synthetic password and a
separate loopback-only network namespace. An ephemeral adb reverse mapping
connects one Android session through a socket pair. The test waits for
MediaCodec rendering and a TextureView update, then checks pointer movement
or its absence on the X server. It never installs the package or connects
to an existing RustDesk service. Keep the namespace isolation in place and
use only synthetic test credentials.
