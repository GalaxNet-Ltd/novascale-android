# NovaScale for Android

NovaScale for Android is an open-source remote DevOps client built around one embedded Tailscale node, Rust-native SSH/SFTP, Ghostty terminal state, and a native Android terminal UI. NovaScale-owned source is licensed under Apache-2.0.

This repository contains the Android application and its build instructions. The Apple-platform product is separate and is not part of this repository or its license.

## Release status

The last tagged release is NovaScale **1.1.0 (version code 7)**. The immutable
[`v1.1.0-play.7` tag](https://github.com/GalaxNet-Ltd/novascale-android/tree/v1.1.0-play.7)
contains the application source, dependency records and matching LGPL source
archive. See [RELEASE.md](RELEASE.md) for the build inputs and source downloads.
The application is distributed through [Google Play](https://play.google.com/store/apps/details?id=cc.galaxnet.novascale).
Historical release tags retain their original source and license terms. Store
submission records and signing credentials live in a separate private workspace.

The Android application includes:

- One app-scoped `tsnet.Server` built from official stable `tailscale.com v1.106.5` with automatic hybrid key exchange for compatible peers. On the first successful discovery in a Ping run, the app can send one TSMP ping through WireGuard to an idle, verified peer. The handshake label uses the current session protocol. Latency and route come from discovery.
- External-browser web login, multiple saved tailnets with one active node, default/custom HTTPS control servers, isolated persisted identities and SSH settings, native profile switching, lifetime peer discovery with an online-only default, route-aware Tailscale ping, logout, and a socket-pair FD bridge for tailnet streams.
- `russh 0.66.2` SSH with Tailscale SSH none, password, and OpenSSH private-key authentication; strict shared TOFU/change host-key handling; PTY resize; and up to six terminal tabs.
- **Settings → SSH Keys** generates ECDSA P-384, P-521 or Ed25519 keys and
  imports OpenSSH and supported PEM private keys, including RSA. Copy the public
  key to the server, then choose it under **SSH settings → Key** for each host.
  Existing inline credentials keep working. **Add to SSH Keys** makes them reusable.
- Android Keystore protects each local private key. Encrypted imports need the
  passphrase once. The saved copy works automatically on reconnect. Keep another
  way into your server because generated keys cannot be exported or restored
  after device loss, uninstall or clearing app data.
- **Settings → Terminal** opens terminal appearance, the gesture guide and integration options. **Settings → Version** shows the app version, build and Tailscale version. **About & legal** includes licenses and the Apple app link.
- **Settings → Terminal → SSH compression** is on by default for all hosts.
  New Terminal, Files and Herdr connections use compression after sign-in if
  the server supports it. Changing the switch leaves open connections alone.
  Check **Connection Security** to see what each connection negotiated.
- **Connection Security** in Terminal, Files and Herdr shows the negotiated SSH
  exchange, verified host fingerprint and rekeys. The client prefers hybrid
  ML-KEM or SNTRUP and supports classical SSH when required. The shield describes
  the SSH exchange independently of your login key and the tailnet handshake.
- Optional tmux and Herdr TUI session discovery in SSH settings. Each tab can open a plain shell, attach to an existing session or create one. Detaching the remote client returns to a shell in that tab. These SSH options are free.
- In another Android app, share one file or image to **NovaScale**. Pick
  a connected **Terminal** tab or a native **Herdr** session. You can
  also find an existing TUI session or Core terminal on a saved host.
  Review the destination, tap **Upload**, then choose **Paste path** or
  **Copy path**. Paste leaves Enter up to you. Shared files keep their
  original bytes, up to 64 MiB for SSH and TUI or 8 MiB for Core.
- To send a file directly to a folder, choose **SFTP folder**, browse
  to the destination and tap **Upload here**. You can change the name
  before confirming. For a folder link, review the resolved directory too.
  Star a folder in Files to find it here next time.
  The transfer needs temporary space on the device.
- In any SSH tab, tap **Paste** above the keyboard to insert text or a web link. If the Android clipboard contains one readable file or image, NovaScale uploads it through SFTP to a private directory under `/tmp` on the SSH host. Choose **Paste path** to insert the path without pressing Enter or **Copy path** to save it for later. Files can be up to 64 MiB and clipboard images up to 8 MiB. Large images may be scaled down.
- **Settings → Background & notifications** shows the optional service for active SSH and native Herdr sessions, session counts and Android battery settings. Enable terminal alerts separately. After more than 30 seconds away or a network change, NovaScale checks resumable connections and keeps responsive sessions. Android can still suspend networking or stop the app.
- **Settings → Terminal → Advanced terminal integration** shows remote titles and command progress by default. Custom SSH tab names take priority. You can turn off either feature separately. Turning off integration keeps host information in alerts and preserves your choices.
- Tap an underlined OSC 8 link in SSH, Herdr Remote or Herdr Core to inspect its destination. Open web links in your browser or NovaScale Browser, compose email, copy or share. A remote file link can open a directory or preview a file over SFTP on the verified SSH host. Plain URLs stay selectable text.
- **Find in terminal** searches local SSH and Herdr Core history. Herdr Remote offers **Find on screen** for the current view. Open either from the terminal menu or press **Ctrl+Shift+F**. The arrows jump between matches. Search text stays on the device.
- Modified keys such as Shift+Enter and Ctrl+Enter send distinct sequences when the remote program requests xterm `modifyOtherKeys` level 2. Kitty keyboard mode takes precedence.
- Connecting a physical keyboard hides the shortcut rows in SSH, Herdr and Remote Desktop. Use the terminal title bar to detach. The Herdr and Remote Desktop keyboard buttons become available again when you disconnect the keyboard.
- `libghostty-vt` 1.1.0 (`vt-1.1.0`), pinned to commit `58deb5fb92503433c9da25047f9e7932b0ef1a2c`, using its stable public C API through NovaScale's incremental snapshot adapter.
- Herdr Remote with native workspace, tab and agent controls, retained sessions, scrollback and terminal keyboard support.
- In Herdr Remote, touch and hold a word to open the Android copy menu. Drag to extend the selection or adjust either handle. Use a physical mouse for remote dragging.
- Herdr Core over SSH with live terminal switching, Spaces, Inbox, pins, registered machines, bounded history and document uploads. Detach keeps the remote process running. Reconnect checks the server, machine and terminal identities.
- In either native Herdr terminal, use **Upload file** or **Upload clipboard image**. Tapping **Paste** with an image on the Android clipboard also starts an upload. Choose **Paste path** to insert the path without pressing Enter or replacing the image. **Copy path** saves the path for later. Herdr Remote requires SFTP and accepts files up to 64 MiB. Core files and clipboard images in either viewer have an 8 MiB limit. Large clipboard photos may be scaled down. Choose **Upload file** to preserve the original.
- Optional on-device alerts from SSH OSC 7501, Herdr Remote and Herdr Core. Choosing Herdr in the SSH picker also enables agent status reports when the host supports Herdr's API bridge and allows additional SSH channels. Tap an alert to return to its live tab, pane or terminal. Background alerts require a live session, a running app and Android notification permission. There is no push delivery.
- Alerts show the host name or address, the reason and an available remote title. Titles may contain private details such as project names. Android notification listeners and lock screens configured to show sensitive content can display these details. The redacted lock-screen preview omits the host and title. Turn off **Show remote titles** to hide titles in SSH tabs and alerts.
- RustDesk-compatible Remote Desktop over Direct IP. Enable Direct IP on the host, then use the separate desktop port (default TCP 21118). Connect over the selected tailnet, subnet route or saved direct route. Use a trusted network or Tailscale because the desktop protocol can be unencrypted. Passwords are optional and can be stored separately after a successful connection. Control requires host permission and a visible frame. Switch displays in the top bar. The lower-right buttons toggle a floating mouse and keyboard with shortcuts for the remote OS. The viewer also supports touch, hardware input and connection statistics.
- Direct SSH hosts alongside tailnet hosts, custom host groups and pinned hosts.
- Kitty graphics for direct PNG/RGB/RGBA uploads, zlib/chunking, Unicode placeholders, and Canvas rendering, with bounded native decoding and cached image assets.
- An independent Android terminal view using hardware-accelerated Canvas, cached fonts/text metrics and retained row drawing commands, with IME/hardware-key input, selection, paste, scrolling and pinch-to-resize.
- An iOS-aligned Compose design system, compact grouped host surfaces, saved-SSH continuation, automatic Terminal/Files connection, and a two-row terminal accessory with a drag arrow pad, one-shot Ctrl/Alt/Shift, bracketed-paste newline, symbols, and F1–F12.
- English-default UI resources with system-selected Simplified Chinese (`zh-Hans`) and Traditional Chinese (`zh-Hant`) across Home, Settings, SSH, Terminal, Files, Preview, accessibility labels, runtime states, and terminal notifications.
- `russh-sftp 2.3.0` directory browsing plus UTF-8 editing for files up to 2 MiB,
  including automatic editor fallback for unsupported preview formats that
  validate as text.
- Browser uses its own authenticated HTTP/CONNECT proxy over the embedded
  node. **Settings → Local Proxy** independently offers HTTP/CONNECT and
  SOCKS5 to other apps. Turning it off leaves Browser connected. Device-local
  destinations are blocked and TLS errors are always rejected.
- Rotate fullscreen video or switch away briefly to keep the current page.
  The browser retains pages for 30 seconds after leaving the app. Music
  from the current tab keeps playing by default on sites that use HTML
  audio, including Jellyfin. Use Android media controls to pause or stop it.
  To pause music when you leave the app, turn off **Settings → Background &
  notifications → Browser → Play audio in background**.
- A source/provenance screen with a packaged Ghostty runtime probe.

See [`TESTING.md`](TESTING.md) for the development test matrix and its recorded limits. Passing the Play review does not replace the remaining device and network checks documented there.

The Android product-fidelity rules and the iOS-to-Android review backlog are in [`DESIGN_SYSTEM.md`](DESIGN_SYSTEM.md).

The published application ID is `cc.galaxnet.novascale`.

In the Play edition, open **Settings → Feedback** to rate
NovaScale on Google Play or send feedback by email. The email draft has
no attachments or session details. After using SSH, Files, Herdr Remote,
Herdr Core or Remote Desktop on two different days, Free and Pro users may
see a Google Play review request when they finish work. NovaScale asks
at most once per version and waits at least 90 days between attempts.
Community builds omit the [review SDK](third_party/play-review/README.md).

Android Pro uses direct, serverless Google Play billing and a native purchase
sheet. Its one-time unlock supports ongoing development and expands saved
tailnets, host groups and daily remote access. The free Play tier includes
three daily native Herdr visits shared between Herdr Remote and Core, plus
three separate desktop visits. Each allowance accumulates short visits across
sessions. Thirty seconds of connected foreground use consumes one visit, with
a maximum of one per session. Desktop starts counting after video appears.
See [TESTING.md](TESTING.md#billing-development-variants)
for fixture tests and the [dependency record](third_party/play-billing/README.md)
for the Play SDK terms and distribution checks.
Community builds include all local features without a billing SDK. Feature
limits are enforced in Free mode; debug builds provide a persistent Free/Pro
override in Settings for testing without checkout. Community builds remain
unrestricted by default.

The Play adapter reads `NOVASCALE_PLAY_BILLING_PUBLIC_KEY` from a Gradle property
or environment variable, falling back to `app/play-billing-public-key.txt`.
The checked-in RSA public key is non-secret configuration for the official
application and accompanies its reproducible source. Forks publishing a separate
Play app must supply their own app's public key. Without a valid key, checkout stays unavailable; fixture tests and
debug Free/Pro controls need no key or Google account.

For internal billing investigations, setting `NOVASCALE_BILLING_DIAGNOSTICS=true`
and `NOVASCALE_RELEASE_TRACK=internal` enables local `NovaBilling` logcat entries:
ownership query status/count and Pro receipt state with a hashed order reference.
Tokens, receipt bodies and raw order/account IDs are excluded. The flag defaults
to false and is rejected for other release tracks; it does not change entitlement
decisions or send diagnostics to a server.

## Build

Requirements:

- Linux x86_64 host
- JDK 17
- Android SDK platform 36 and Build Tools 36.0.0
- Android NDK 28.2.13676358 (r28c)
- Go 1.27.4 (the AAR script selects the pinned toolchain automatically)
- Rust 1.89 or newer with `aarch64-linux-android` and `x86_64-linux-android` targets
- `curl`, `tar`, `unzip`, and `readelf`

Zig 0.17.0 is downloaded and checksum-verified by the native build when absent. Go mobile tools are built from the locked module graph.

From this directory:

```bash
export JAVA_HOME="$HOME/android-studio/jbr"
export ANDROID_SDK_ROOT="$HOME/Android/Sdk"
./gradlew :app:testCommunityDebugUnitTest :app:lintCommunityDebug :app:assembleCommunityDebug
./scripts/verify-debug-apk.sh
```

The community APK is `app/build/outputs/apk/community/debug/app-community-debug.apk`
(`cc.galaxnet.novascale.community.debug`). Local Play-development builds use
`:app:assemblePlayDebug` and `cc.galaxnet.novascale.debug`; neither debug identity
overwrites the published app.

## Release build inputs

Development builds use version `0.1.0-dev`. A Play release requires an explicit
version name and code, a public URL for the corresponding source tag, and upload
signing values. Gradle reads these from `NOVASCALE_VERSION_NAME`,
`NOVASCALE_VERSION_CODE`, `NOVASCALE_SOURCE_URL`, and the
`NOVASCALE_UPLOAD_*` environment variables. `./gradlew playReleaseBundle`
validates these inputs and writes the AAB under
`app/build/outputs/bundle/playRelease/`. Release packaging checks the documented
source/dependency licensing boundary; the LGPL source bundle and public source
tag must match the distributed artifact.
No signing key is included here.

## Persistent test emulator

The repository includes a helper that creates a dedicated API 33 Google Play
AVD, leaves its userdata intact, builds the latest debug APK, installs it as an
update, and launches NovaScale:

```bash
./scripts/run-emulator.sh
```

Authenticate the embedded tailnet once inside that emulator. Later runs reuse
the named `NovaScale_API_33` AVD and use `adb install -r`, so app-private
Tailscale state, SSH profiles, and known-host records remain in place. The
script never uninstalls NovaScale, clears app data, or wipes/deletes the AVD.

The helper now defaults to the community debug identity. Set
`NOVASCALE_BUILD_FLAVOR=play` for private Play-development testing. Existing
`cc.galaxnet.novascale` installations/data are retained separately; the helper
does not migrate or clear them.

Useful commands:

```bash
./scripts/run-emulator.sh start       # Start without rebuilding/installing
./scripts/run-emulator.sh install     # Build/install/launch on the same AVD
./scripts/run-emulator.sh --no-build  # Install the existing debug APK
./scripts/run-emulator.sh status
./scripts/run-emulator.sh stop        # Clean shutdown; userdata is preserved
```

Use `./scripts/run-emulator.sh --help` for headless/cold-boot and AVD overrides.
Authentication may still expire or be revoked by the tailnet control server.

## Source boundaries

- `app/`: Compose application, feature controllers, and Android/native adapters.
- `core-api/`: stable Kotlin contracts and Ghostty snapshot parser.
- `terminal-ui/`: NovaScale-owned cached Canvas renderer and Android input/selection surface.
- `native/nova-tailnet-go/`: NovaScale Go wrapper over pinned official Tailscale source.
- `native/nova-core-rust/`: JNI boundary, `russh`, `russh-sftp`, and Ghostty ownership.
- `native/nova-ghostty-zig/`: narrow `libghostty-vt` adapter.
- `third_party/`: immutable upstream pins and modification/provenance records.

## License

NovaScale-owned source is licensed under Apache-2.0. Third-party components keep
their respective licenses, including the LGPL editor libraries and Google's
Play SDK terms. See `LICENSE`, `THIRD_PARTY_NOTICES.md`, and
[LGPL source/relinking instructions](third_party/lgpl/README.md).
Historical GPL releases retain their original licenses. The former Termux-derived
view is recorded under `third_party/termux/` for those releases and is no longer
part of the current implementation.
