# Android architecture

NovaScale uses one in-process Tailscale node for its Android features. Kotlin
coordinates the application lifecycle and exposes the node through a
`TailnetBackend` interface. The Go package in `native/nova-tailnet-go/` owns
the `tsnet.Server` and provides login, peer discovery, dialing, and local
proxy operations. Its versioned Tailscale dependency is pinned in `go.mod`.

SSH and SFTP run in the Rust library at `native/nova-core-rust/`. Kotlin hands
each dialed full-duplex file descriptor to Rust once; network payloads do not
pass repeatedly through Kotlin or JNI. The Rust core uses `russh` and
`russh-sftp`, applies the same strict host-key policy to terminal and file
connections, and owns terminal state through the public C API adapter for
`libghostty-vt` in `native/nova-ghostty-zig/`.

For SFTP downloads to Android documents, Rust owns a duplicate of the
destination descriptor. Kotlin holds the original until Rust reports that
the write and flush succeeded. Detaching the original would notify the
document provider too early, allowing Downloads to index an empty file.
Failed or cancelled writes close with an error and request deletion of
the partial document.

Each SSH session offers three ML-KEM hybrids, both SNTRUP761/X25519 names,
then Curve25519 and SHA-2 Diffie-Hellman in the same handshake. The
[source record](third_party/russh/README.md) documents the SNTRUP prerelease
and its audit status. The SSH handler records the negotiated names and verified
host fingerprint. Only authentication releases the initial snapshot to the
UI. Later exchanges update one pending snapshot per session, preserving the
original exchange, strict KEX and a monotonic count. The indicator uses exact
algorithm names. A secondary upload consumes its own events independently.

The shared SSH dialer reads one DataStore preference before each connection,
including reconnects and separate SFTP uploads on either route. A missing
preference enables compression. A read error leaves it off for that attempt.
The client offers delayed `zlib@openssh.com` followed by `none`, or just `none`
when disabled. Compression starts after authentication. Active sessions retain
their original preference across rekeys. Connection Security reports what the
server and client negotiated in each direction.

The Android `app/` module uses Compose for application screens. `terminal-ui/`
contains NovaScale's independent Apache-2.0 Canvas renderer, input handling and
selection UI. Per-view font/measurement caches and retained GPU row commands
reuse unchanged content. It renders batched Ghostty snapshots rather than maintaining a
second terminal emulator. `core-api/` defines the boundaries between the app,
terminal UI, and native protocols.

The retained native render state exports versioned incremental frames: an
opaque row identity directory plus changed row content. Unchanged Kotlin rows
and GPU commands survive scrolling. A failed decode retries a complete frame;
Ghostty pointers never escape the terminal lock. Synchronized-output holds
retain owned rows and image pixels, with a one-second native deadline that
releases forgotten holds even if the SSH stream is idle. See the
[adapter contract](native/nova-ghostty-zig/README.md) for wire format and limits.

The public Ghostty cell and grid APIs supply OSC 8 spans for changed rows.
Their bounded URI bytes participate in row comparison and synchronized output.
This prevents a changed destination behind identical text from reusing the old
target. Kotlin decodes a destination on interaction. Android validates the URI
and displays the destination before a normal tap can trigger any external action.
Selection and accessibility text contain only the label. Input bindings and row
identity guard delayed taps and mouse passthrough.

A file link can only use the originating connection's SSH configuration, route
and verified host key. A dedicated SFTP session lists the target's parent,
resolves the exact entry once, then uses normal directory or preview handling.
The terminal sheet owns that session. Dismissing it from any depth checks
for unsaved edits, closes its session and restores terminal focus.
The shell's hostname can differ from its SSH address. An unrecognized file
authority requires an explicit choice of the connected host even on Ctrl+click.
It never selects a network destination. Without a verified endpoint, including
on a registered machine behind Herdr Core, only copying is available for files.
Links opened in NovaScale Browser use its authenticated proxy, profile checks,
destination restrictions and TLS policy. The menu explains why the in-app
action is disabled for device-local addresses.

Local Find uses Ghostty's public search API. A worker acquires the same
terminal mutex for each search pass and yields between batches. The adapter
returns cell ranges for the matching frame revision. A jump that scrolls the
viewport uses the existing snapshot event and incremental renderer. The view
draws highlights outside the row caches. Session, attachment and Find
identifiers prevent a retired view from moving another terminal or clearing
a newer search. Queries are transient and never enter remote input, session
metadata or logs. Only SSH and Herdr Core retain local history. Herdr Remote
searches the displayed screen.

Session owners live in the application; navigation lives in each activity's
ViewModel. The launcher activity uses `singleTop` so reopening the app preserves
the current screen and selected terminal tab. Explicit SSH document windows use
a separate, non-exported `TerminalWindowActivity` with standard launch mode,
sharing the same session registry while keeping independent navigation. Brief
backgrounding does not mean detach; explicit Back/Detach still returns to the
host or session list. This does not promise recovery after process death.

The application measures absence across all started windows. A return after
more than 30 seconds or a change of the default network lets each established
attachment check its connection once, when visible. A single application
callback observes handovers. No periodic warmup or node restart is required.
An SSH global request checks tmux and Herdr CLI transports without sending
terminal input. Both success and refusal confirm a response from the server.
A five-second timeout or confirmed loss allows an exact reattachment.
Cancellation preserves the existing connection. Plain shells stay attached.

The optional terminal service tracks SSH and both native Herdr clients. Its
status reflects successful foreground promotion and current session counts.
An unavailable service can be retried from Settings while visible. Service
priority cannot establish socket health. Only enabling terminal alerts asks
for notification permission. The service can run even when alerts are blocked.
Battery guidance links to Android App info without requesting an exemption.

Herdr Remote checks the retained endpoint after a long absence or handover. A
matching health pong and coherent display must arrive within five seconds;
otherwise it replaces the client SSH connection and attaches to the same named
remote session, with a twenty-second reconnect deadline. The existing terminal
stays visible with a restoring status. Input remains gated until the display is
current, and recovery time does not accrue usage. Leaving the screen cancels
recovery; it neither restarts remote shells nor replays pending input/actions.

Herdr Core uses a generation 1 subscription on a verified SSH exec channel.
Inventory, workspace selection and terminal switching share one connection.
The client validates the persistent Core and machine identities before
using a selected terminal. Pickers share a single application-owned stream of
committed pin identifiers. Input, uploads and acknowledgments are tied to
the current viewer generation. The file picker uses an app-private staged
copy with a size cap. Switching a terminal invalidates stale input.

The SSH accessory Paste button accepts a single clipboard file or image.
Plain text and web links still use the terminal's existing paste mode.
Both native Herdr viewers also use this uploader for documents selected
in Android's file picker and for explicit clipboard image uploads.
The client decodes the image and writes a PNG off the main thread. The
input and output each have an 8 MiB limit. A source may have at most
8,192 pixels per side and 33,554,432 pixels overall. Photos above 8,388,608
pixels are decoded to at most 2 million pixels. If a smaller source
overflows during conversion, the client resets the file and retries once
at reduced resolution. Staging unlinks the cache file before the first
byte is copied and passes its descriptor to Rust.

Core sends files through `terminal.put`. Herdr Remote and standard SSH
tabs open a separate SFTP connection using the original route and
verified SSH host key. Herdr Remote rechecks the session, server boot
and focused pane before handoff. Standard SSH rechecks the native session
and shell epoch so detaching a multiplexer invalidates its input. The client
creates a private directory under `/tmp` and verifies permissions, file
size and server acknowledgement. After confirmation, **Copy path** puts
the literal path on the clipboard. **Paste path** checks the displayed
input binding and original SSH tab, Core viewer or TUI pane again at the tap.
It uses the current terminal paste mode without reading or replacing
the clipboard. Both direct and later accessory paste quote the path for a
shell when needed.

Ghostty emits OSC 7501 through its public program-status callback. On SSH,
the first resumed view and last paused view control terminal focus. Ghostty
encodes focus changes only when the program requests mode 1004. Focus
commands carry the shell epoch and detach clears the old mode.

The adapter captures OSC 0/2 titles and OSC 9;4 progress using the public
callbacks. Working OSC 7501 records supply progress when OSC 9;4 is absent.
Rust coalesces display changes into complete, epoch-bound metadata updates.
Alert titles come from the specific report or the title at the instant the
report was parsed, so a later prompt in the same read cannot replace them.
The app keeps remote titles out of saved tab names and navigation identities.

The SSH picker's Herdr client can consume OSC 7501 inside its panes. A
read-only observer subscribes to the named session through Herdr's
`remote-api-bridge` on the same authenticated SSH connection. It starts
with a silent pane list, refreshes subscriptions when panes change and
checks for a new completion sequence before treating idle as completion.
An unavailable bridge leaves the PTY usable. Detach ends observation.

Native Herdr Remote pairs explicit completion and attention events with
agent transitions. If the corresponding screen frame is still in flight,
the client waits up to five seconds for the live pane to be actionable.
Core uses its own terminal status subscription. Both clients process
ordered events before display updates are coalesced.

Alerts combine a local reason, live host details and an optional bounded
title. The public lock-screen version contains only the provider and reason.
Separate notification group keys keep the ongoing service and task alerts
from sharing an automatic launcher shortcut. Only a random, expiring,
single-use receipt enters the intent. Its destination stays in memory and
is revalidated when opened. There is no push registration or background poller.

The RustDesk-compatible viewer opens a separate port on the configured
host using the shared stream dialer. The Rust client implements the
[Direct IP protocol](third_party/rdweb/README.md). It owns the socket,
authentication, display selection, input permissions and bounded compressed
video queue. The Android decoder consumes complete access units and renders
directly to a Surface. Only a presented frame for the current display enables
input and foreground usage. A display change starts a new decoder generation
and moves the capture subscription. Late video is acknowledged and discarded.
When the requested display has no confirmed picture after six seconds, the
client requests a fresh picture from the previous monitor before restoring
input. The remote OS selects accessory key labels. Each armed modifier applies
to one shortcut and resets when the input target changes.

On return or handover, the viewer requests a fresh
frame over the existing stream. A stalled stream gets five seconds before
recovery. Only a saved password or host approval supports automatic sign-in.
Rotation preserves the viewer owner. Desktop
passwords use Keystore-backed authenticated encryption bound to the route,
host and port. Desktop use and native Herdr use have separate Room ledgers.

Browser and Local Proxy use independent authenticated loopback listeners over
the same embedded node's `Server.Dial`. WebView uses a process-wide HTTP/CONNECT
rule with implicit bypasses removed. It waits for the active profile's bound
endpoint and proxy acknowledgement before loading. The browser password and
challenge realm are generated for each listener and held in memory. Settings
controls only the external HTTP/CONNECT and SOCKS5 listener. Local Proxy
credentials and saved SSH secrets use Android Keystore-backed encryption.
The app keeps tailnet state in private storage and disables upstream remote
diagnostic log uploads.

Browser windows share the route while each window owns its WebViews. MainActivity
handles orientation and size changes in place. Stopping the last activity keeps
an existing browser session for 30 seconds. A profile switch, logout or loss of
the running node invalidates both listeners and closes their tunnels immediately.
The browser disposes revoked pages even while the window is stopped.

Background audio extends the existing route while music plays in the active
tab. It defaults to on when no preference is stored. A saved off choice or a
read failure keeps playback in the foreground.
The WebView owns playback and audio focus. The app checks playback state of
HTML audio elements without exposing a native JavaScript interface or copying
stream URLs, cookies or titles into Android's media session. A separate
`mediaPlayback` foreground service supplies generic play, pause and stop
controls. Pausing allows 30 seconds to resume or move to the next song.
Stopping, detaching the page or losing the session releases playback ownership.
This service never enables Local Proxy or extends external sharing.

SSH Keys is an installation-wide library. Tailnet and traditional host
credentials stay separately scoped. Each new encrypted host record is bound
to its scope and host ID. A managed credential contains only the key UUID
and expected public fingerprint. Version 1 inline keys continue to work
until the user links a library key and saves the host. Removing a profile
leaves the library intact.

The Android Keystore holds one non-exportable AES-256-GCM key per UUID.
Room stores the encrypted SSH key, IV, tag and public metadata. The version,
UUID, algorithm and fingerprint are authenticated. Creation and deletion are
journaled across Room and Keystore. A missing alias or failed integrity check
blocks use. The library and encrypted host records are excluded from backup
and device transfer.

Import uses a temporary document grant or an explicit paste. Rust bounds
key parsing and password derivation before producing a canonical key. During
login, Kotlin resolves the chosen reference again after dial and passes a
short-lived byte array separately from the JSON control request. The private
SSH key is decrypted in app memory for use. Rust reconstructs and checks the
fingerprint, verifies the host before signing and clears the key material.
Deletion cancels pending uses and blocks future attempts. An authenticated
session can finish. Removing local credentials leaves server authorization
unchanged.

The repository includes build scripts and dependency locks for the Go, Rust,
Zig, Gradle, and Android components. `third_party/` records upstream pins and
adaptations, and `THIRD_PARTY_NOTICES.md` lists bundled licenses. Play
submission records, service-account credentials, and upload signing material
are maintained outside this public source repository.

## Incoming files

An exported activity validates a single Android SEND attachment and its
temporary read grant. Only the receiving window owns the in-memory request.
A configuration change can retain it. A process restart requires a fresh
share. The sender cannot specify a destination, paste text or submit input.
The app resolves targets from its own host stores and live controllers.
An unstable ContentProviderClient allows reacquisition if the sender dies
during query or open. Only opening can be retried, once, before reading.

On Android 15 and later the receiver also checks the launching caller.
Android 16 and 17 can record a denial for a readable MediaStore image when the
window manager lock prevents a provider check. In this case require the
exact MediaStore item in the single clip, the intent's read flag, no prefix
flag and an explicit URI grant to NovaScale. Android checks the sender
when granting the clip. If Android exposes the sender UID, recheck its
access as well. Only user 0 can treat `0@media` as local `media`.

The SSH tab and Herdr views bind confirmation to a live input target.
The active viewer rechecks the connection and pane or terminal before
paste. Herdr discovery uses the same visit admission as opening a session
inside the app. Core uploads use the selected machine's file protocol.
SSH and TUI use an independent, host-key-verified SFTP transfer.

Files stores directory favorites in Room with an encrypted payload bound
to profile and host identity. Folder transfers stage the original asset in
an unlinked private file before dispatch. They reserve 16 MiB of cache
space and pass one descriptor to Rust. For a directory link the favorite
binds both the browsed and resolved paths. The SFTP client writes to the
resolved parent and checks the alias, parent and occupied names before
writing and before rename.
Remote servers control rename semantics and concurrent filesystem changes.
