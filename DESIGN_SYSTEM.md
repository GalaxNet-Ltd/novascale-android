# NovaScale Android Design System

## Goal

NovaScale should feel like the same product on iOS and Android. The iOS 1.6
application is the interaction reference; Android uses the owner-approved monospace and high-contrast neutral visual style while keeping native
Compose navigation, typography, touch behavior, accessibility, and system
integration.

This document covers the focused Android release only: tailnet login and host
discovery, host detail, SSH setup, Terminal, Files, Settings, and open-source
notices. Features outside the Android MVP are not reproduced merely because
they exist on iOS.

## Product principles

1. **Host first.** Terminal, Files, and SSH settings always belong to a selected
   host. Home shows hosts; host detail shows the available actions.
2. **Configuration is a gate, not a launch screen.** Selecting Terminal or Files
   opens SSH Settings only when the host has no usable saved profile. Saving
   continues the pending action. A configured host goes directly to the tool.
3. **Sessions are immersive.** Connection progress, host-key verification,
   reconnect, tabs, terminal content, and the accessory keyboard belong to one
   terminal surface. Generic SSH form fields do not remain in the normal
   terminal path.
4. **Compact, calm surfaces.** Use grouped rows and restrained borders instead
   of a stack of large elevated cards. Technical values are monospaced and
   secondary metadata is quiet.
5. **Semantic color only.** Brand color indicates a primary action or selection;
   green, red, amber, and blue are reserved for status and feature semantics.
6. **Native Android behavior.** Minimum 48 dp touch targets, predictive/system
   back compatibility, scalable text, TalkBack labels, hardware keyboard input,
   and IME-safe layout take precedence over pixel-copying UIKit.

## Foundations

The semantic roles follow iOS. The palette and interface typography were revised
for Android at the owner’s request on 2026-09-22. `NovaDesignSystem.kt` is the Android source of truth.

### Color roles

| Role | Light | Dark | Use |
| --- | --- | --- | --- |
| Primary | `#3656C9` | `#99B4FF` | Primary actions, selection, Terminal icon |
| Primary shade | `#233EC7` | `#3B57E3` | Pressed/emphasized brand surface |
| Accent | `#52E099` | `#1C5C38` | Supporting accent only |
| Background | `#F3F4F6` | `#0B0F14` | Screen canvas |
| Surface | `#FFFFFF` | `#151B23` | Grouped rows and cards |
| Text primary | `#111827` | `#F3F6FA` | Primary content |
| Text secondary | `#465363` | `#B8C3D1` | Metadata and helper content |
| Border subtle | `#CBD2DC` | `#354150` | Flat surface separation |
| Connected | `#087F5B` | `#4DD89C` | Online/success state |
| Disconnected | `#D9262C` | `#E8595E` | Offline/error/destructive state |
| Warning | `#A35400` | `#FFB454` | Waiting or attention state |
| Info | `#176DA5` | `#569ED2` | Informational state |
| File | `#956600` | `#E4BE25` | Files action |

Primary text contrast against the main canvas is 16.12:1 in light mode and
17.73:1 in dark mode. Secondary text against card surfaces is 7.84:1 and 9.70:1.
Material surface-container roles are neutral too, preventing default lavender
fills from reappearing in browser controls and dialogs.

### Spacing and geometry

- Base spacing scale: 2, 4, 8, 16, 24, 32, and 48 dp.
- Screen margin: 16 dp.
- Standard row gap: 12 dp; grouped row padding: 16 dp horizontal and 12 dp vertical.
- Corners: 8 dp controls, 12 dp cards, 16 dp prominent groups, 24 dp large content cards.
- Touch targets: at least 48 dp on Android.
- Status dots: 8 dp standard, 6 dp compact.
- Host rows: at least 64 dp high.

### Typography

- Use bundled JetBrains Mono for every Material typography role and respect user
  font scaling. Android fallback covers CJK and other missing glyphs. Terminal
  preferences, editors, and website typography remain independently controlled.
- Use regular weight for content/list titles and medium weight for headings,
  section labels and buttons. Avoid synthesized semibold/bold from the bundled
  regular face. Ordinary toolbar titles use 18 sp; body roles use 15/14/12 sp.
  Monospace UI text uses zero added letter spacing and disables synthesized font
  weight/style. Hierarchy comes from size, spacing and semantic color; saved
  terminal fonts/sizes and ANSI bold/italic rendering remain independent.
  Keep Android font scaling and terminal/editor font preferences independent.
- Use the system monospace family for IP addresses, hostnames, ports,
  fingerprints, paths, and terminal content.
- Terminal defaults to 16 sp on compact Android screens. Pinch zoom remains
  available from 8 to 40 sp; settings persistence is a follow-up slice.

## Component patterns

### Compact sheet actions

Use [`NovaSheetActions` and `NovaSheetButton`](app/src/main/java/cc/galaxnet/novascale/ui/NovaButtons.kt)
for one or two persistent actions below a selectable list. The list stays
flat and scrolls independently. Keep the standard form, dialog and destructive
buttons for their existing roles.

| `NovaSheetButtonStyle` | When to use it | Example in the SSH sheet |
| --- | --- | --- |
| `Tonal` | The preferred alternative to a list selection | New session when sessions exist |
| `Neutral` | A second way to proceed | Plain shell alongside New session |
| `Primary` | The explicit confirmation of a staged choice, or the main action when the list is empty | New session with no sessions, or Plain shell alone if no tool is available |

- Put the actions directly after the list. Give each button `Modifier.weight(1f)`. The row owns the 16 dp margins and the 8 dp gap between actions. The sheet owns the navigation inset.
- Leave out extra bottom padding on the list. The row and each button contribute 4 dp apiece to the 8 dp visible gap. The inner 4 dp belongs to the click target.
- Center the localized label. Add an 18 dp icon only when it helps distinguish the action, such as Create, Plain shell, Import or opening an external browser. Omit the icon gap for plain text. Allow paired labels to wrap and match both heights. Keep the 40 dp minimum face, 12 dp corners and at least 48 dp of interactive height. Use one click handler for the entire target.
- Take colors from the sheet theme. Tonal uses the primary container pair. Neutral uses the light surface or dark high container. Its optional icon uses primary. Primary uses the primary fill and its contrasting foreground.
- At rest use 1 dp of elevation. Pressing removes it and shows a ripple. Keyboard focus adds a ring. Disabled actions have no elevation.

Check both themes, enlarged text, keyboard order and localized labels. Verify
finger and mouse input at both edges and confirm the gap ignores taps. The
[SSH picker](app/src/main/java/cc/galaxnet/novascale/terminalfeature/ShellSessionPicker.kt)
and [its interaction checks](app/src/androidTest/java/cc/galaxnet/novascale/browser/ShellPickerUiChecks.kt)
show the pattern.

Use `NovaNeutralButton` for Paste key and Copy fingerprint. These standard
48 dp buttons share the raised surface, focus ring and press feedback. Keep
Choose file and Copy public key filled. Keep the 40 dp face for compact footers.

### Overflow menus

- Align every label to the same starting edge. Reserve trailing icons for
  state or context, such as the current selection, SSH exchange or opening a
  new window. Keep the written exchange summary and accessible toolbar shield.
- Use `NovaMenuDivider` between groups of related actions. Omit separators for
  missing groups and short menus with one purpose. Keep long menus scrollable.
- SSH groups tools above Close session. Herdr groups tools, navigation,
  uploads and session actions. Retain the TUI host and session as a heading.
  Keep Close last with an error-colored label and confirmation. Dismissing the
  menu restores focus without changing the terminal's dimensions.
- Files groups upload and creation, optional Connection Security and view
  options. Browser groups page actions, Copy and Share, then view and tab
  controls. Keep the navigation toggle directly below Close tab.

### Herdr pickers

Use [HerdrPickerSheet](app/src/main/java/cc/galaxnet/novascale/herdr/HerdrPickerSheet.kt)
for Core terminals, native TUI sessions, workspaces and agents. Fit short lists
to their contents and let longer lists scroll above the footer. Keep at least one
complete row usable in landscape with enlarged text.

- Show the host once. Keep Refresh and Advanced in the connection header.
  The shared free visit count opens the full rules, including reservations and
  the reset time. Keep connection errors visible even when choices remain.
- Core opens a terminal directly. Distinguish same-name terminals by machine
  and ID. Announce the current selection and give each pin its own accessible
  name. Keep the active section visible when opening from the terminal menu.
- Core’s New terminal and TUI’s New workspace use `Tonal` beside existing
  choices. An empty filter can still have terminals in other sections. Reserve
  the solid creation button for an empty Core that supports creation.
- TUI stages a session before connecting. Place `Tonal` New session before
  `Primary` Connect. Choosing a name selects the row. Only Connect can start
  the session. Keep name and executable fields reachable with the keyboard open.

### App shell

- Android has Home, Browser, and Settings. While a webpage is open, browser
  controls replace the application bars; Close/Home returns to the start page.
- A destination pushed from either tab uses an icon-only back affordance and a
  compact title. The bottom bar remains the stable top-level anchor but should
  not compete visually with a full-screen terminal.
- Use platform icons, never text glyphs such as `⌂` and `⚙`, for app navigation.
- Selected bottom-navigation icons and labels use Primary without a same-hue
  selection pill. Unselected icons and labels use Text secondary.

### Icon color treatment

- Ordinary action, navigation, status, file, and empty-state symbols are drawn
  directly on the containing surface. A colored outline must not be placed on a
  translucent fill made from the same color.
- Semantic color belongs to the symbol: Primary for Terminal and general
  actions, File for folders/files, Info for Ping and previews, Connected for
  successful state, and the theme's contrasting error foreground for destructive actions.
- Filled icon buttons are reserved for a strong primary action and must use a
  contrasting on-fill foreground, such as the white Play symbol on Primary.
- Host platform marks are the deliberate exception: their white artwork sits
  on a solid or gradient platform tile so operating-system identity remains
  recognizable at a glance.
- Terminal accessory icons use transparent key surfaces and separate semantic
  foregrounds; the navigation icon stays unboxed until a drag is active.

### Home and host rows

- Home leads with the `Hosts` title and a compact tailnet status row/chip.
- Tailnet hosts default to `Online only`; the chip changes only presentation
  state and never replaces the application-owned IPN peer snapshot.
- Each host row contains a platform tile, host name, online dot, one best
  address, optional OS metadata, and a trailing chevron.
- The whole row opens host detail. A direct Terminal shortcut can be added only
  when its touch target and session count behavior match the iOS reference.

### Host detail

- Keep the host summary above a responsive action-card grid (144 dp target
  minimum width, 120 dp minimum height, wrapping text at larger font sizes).
- Actions: Terminal (SSH), Web Access (HTTP/HTTPS), Files (SFTP), Ping (Diagnostics).
- SSH settings is an accessible toolbar action, not a separate settings group.
- Web Access prefills the selected host and lets the user choose the URL/port and
  press Go. Port presets never trigger unsolicited navigation.

### SSH settings

- Show host information as read-only metadata.
- Editable fields are Port, Username, and authentication method, followed only
  by fields required for that method.
- Save is the primary action. When settings were opened as a prerequisite,
  successful save immediately continues to Terminal, Files or Herdr.
- Key opens the shared SSH Keys picker for both host types. Show the selected
  label, algorithm and fingerprint. Preserve inline credentials behind **Saved
  on this host** and offer **Add to SSH Keys**. An unavailable reference must
  offer a replacement without selecting a different credential automatically.
- Settings → SSH Keys uses the same Generate and Import sheets. Show recovery
  and passphrase consequences before saving. The details screen offers public
  key and fingerprint copy actions, rename and deletion with affected hosts.
- Place the global **SSH compression** switch in Settings → Terminal. Explain that it applies to new connections on every host.
- Passwords, private keys, and passphrases keep the existing Keystore-backed
  encrypted storage boundary.
- Terminal, Files and Herdr use an accessible shield and **Connection Security**
  action for an authenticated session. Distinguish hybrid, classical and
  unconfirmed SSH exchanges in words. Reserve the detailed parameters for
  the sheet and preserve the terminal canvas and tab layout.

### Terminal

- Open and connect immediately from a configured host.
- During dialing and SSH negotiation, show an immersive terminal-colored loading
  surface with endpoint and status. Do not show editable credentials.
- On recoverable failure, show Retry and SSH Settings actions.
- Connected layout: compact tab strip, terminal canvas, and an accessory row
  attached above the IME.
- The header shows detach/back, host status, add-tab when applicable, and one
  overflow action. New-window and destructive close actions do not compete
  with terminal content; closing a live tab or group requires confirmation.
- Multiple tabs use stable user-visible names. Tap selects; long-press opens
  rename and close actions without permanently spending tab width on close
  icons.
- Open Find from the overflow menu or Ctrl+Shift+F. Replace the header and
  accessory with a single terminal-themed search bar. Keep the query, result
  position, previous, next and close actions visible while the IME is open.
  Use **Find on screen** when the host owns history. Mark the selected match
  with a solid amber fill and dark text. Other matches use a translucent
  tint and underline. Close or Escape returns to the terminal.
- When a physical alphabetic keyboard becomes available, dismiss the IME,
  clear one-shot modifiers and keep typing focused on the terminal. Hide
  both accessory rows and any open key panel even if Android later shows
  the IME. Leave Detach in the title bar. Disable the Herdr keyboard action
  until the keyboard is disconnected or folded away.
- On touch devices both accessory rows remain visible while input is expanded. The primary row
  contains session actions, Esc, Ctl, Alt, Tab, navigation, and paste. Compact
  windows use a compact navigation icon with direction feedback, hold-to-repeat, and
  tap-to-open discrete arrows; windows at least 600 dp wide show separate arrows.
  The second row pins Shift and bracketed-paste newline at the leading edge and
  Special Keys and Hide keyboard at the trailing edge. Symbols, F1–F12,
  PgUp, PgDn, Home, End and forward Delete scroll together above a position
  indicator. Modifiers invert their colors while selected and apply once
  across accessory, IME, and hardware input. Rows are 36 dp high. Use 12 sp
  medium system text for primary keys, 14 sp monospace text and at least
  36 dp width for scrolling keys, and 16 dp icons. The compact navigation
  target is 34 × 36 dp without a ring. Discrete arrow choices retain 48 dp
  height. Font scaling remains enabled.
- Special Keys temporarily uses the software keyboard’s space. Keep the editor
  focused and the two rows available. One selection returns to typing. Back
  or another tap on Special Keys cancels. Reorder supports holding and dragging,
  tapping a source then destination, and TalkBack move actions. On pickup,
  give haptic feedback and open a visible gap. Slide neighbors aside as the
  gap moves, including during edge scrolling. Drop to save the new position.
  Cancellation restores the previous order. The grid and strip share one
  device-local order. Use at least 48 dp grid targets and enlarge them for
  scaled text.
- Hold Hide keyboard to switch to Quick Keys. Keep 1, 2, 3, up, down, Enter
  and the keyboard button on one row. Enter sends Return. Tapping the keyboard
  button restores typing. Holding it or pressing Back dismisses Quick Keys.
- Terminal chrome follows the active terminal palette; controls use transparent
  or subtly tinted surfaces so content remains dominant.

### Remote Desktop

- Open connection setup over the selected host using the same
  [NovaPickerSheet and NovaPickerHeader](app/src/main/java/cc/galaxnet/novascale/ui/NovaPickerSheet.kt)
  as the Herdr pickers. Show the host once, with setup help and Close in
  the header. Keep the address, route and Direct IP warning visible in the
  form. Use the shared visit summary for the separate Desktop allowance.
- Keep the form scrollable above a single `Primary` Connect action using
  [compact sheet actions](#compact-sheet-actions). Mask passwords when the
  sheet opens. Dismissing setup leaves the host in place. Only a connection
  attempt takes over the screen. Return to the sheet on a retryable failure.
- Keep Close, host identity and More visible during pinch and pan. Clip the
  scaled picture to the viewport below the top bar. When the host advertises
  multiple displays, add a monitor selector with the current display number.
  Show dimensions and a checkmark in the menu. During a switch, show the
  destination and disable remote input until a new picture is presented.
- Float Mouse and Keyboard together in the lower right of the viewport,
  above the IME and accessory row. Give each a 48 dp touch target, a visible
  filled selection and an accessible checked state. Hide both in view-only mode.
  With a physical keyboard, keep Keyboard visible, unchecked and disabled.
  Hide the shortcut row and clear its modifiers. Mouse remains independent.
- When the keyboard leaves less than 168 dp for the viewer, place the
  scrollable shortcuts and controls beside the title to keep the picture
  visible. If less than 48 dp remains below the toolbar, hide the mouse and
  its toggle temporarily. Restore the previous selection when space returns.
- Aim with the arrow tip. Move the grip to keep the split buttons and wheel
  clear of the dock and the target. The tip follows the picture during zoom
  and keyboard resizing. Letterbox margins are outside the remote desktop.
- Draw the floating mouse at 112 × 132 dp with a 20 dp arrow. Keep the
  left button, wheel and right button targets 48 dp wide each. In a short
  viewport above the keyboard, move the grip beside the buttons.
- Use one compact, horizontally scrollable shortcut row. Map the host's
  modifier labels to Windows, Option and Command, or Alt and Super. Retain
  full accessible labels, a distinct selected state and a long press for
  pressing the system key alone. Reset armed modifiers on dismissal or a
  change of input target.

### Files

- Files uses the same saved-profile gate and strict known-host policy as
  Terminal.
- The browser uses compact tappable breadcrumbs for every ancestor, keeps
  in-folder search collapsed until requested, and presents item actions in a
  native bottom sheet.
- Preview and editing are immersive. A dirty editor cannot be left without an
  explicit Save, Discard, or Cancel decision.
- Directory rows use folder/file semantics, monospaced paths, and native Android
  file-picker integration for import/export.

## Feature fidelity backlog

| Slice | iOS reference behavior | Android acceptance test |
| --- | --- | --- |
| Shell/Home | Compact host cards, platform/status identity, restrained grouping | API 28/36 light and dark; large font; TalkBack order |
| Tailnet path | Online-only host default; ten-round Ping route and latency detail | Direct, DERP, peer relay, timeout, retry cancellation |
| SSH continuation | Missing config asks once; saved config continues pending action | New host → Settings → Save → Terminal; configured host → Terminal directly |
| Terminal foundation | Full-screen session, readable type, tabs, accessory keys | Real Tailscale SSH; password; key; rotation; IME; hardware keyboard |
| Terminal polish | Themes, saved font, selection, URLs, scrollback, session detach | Five themes; copy/paste; `tmux`, `vim`, Unicode/CJK/emoji stress |
| Files | Native grouped browser/editor using shared SSH policy | Browse/edit, host-key mismatch, interrupted transfer, SAF import/export |
| Settings/legal | Grouped native settings and source/notices screens | Dark mode, backup exclusions, dependency notices, source tag link |

## Review rule

Every UI slice should be reviewed side by side with the corresponding iOS
screen and against Android accessibility/system conventions. “Same feel” means
matching hierarchy, density, color semantics, state transitions, and quality;
it does not mean reproducing an Apple-only control when Android has a stronger
native convention.

### Browser

- Use a ready-to-browse start page with URL input, IME Go, and host port presets.
- Keep page content above compact bottom controls: address/edit, back, forward,
  reload/stop, tab switcher, and a menu for start page, link copy/share, desktop mode, and close.
- Address editing uses a keyboard-aware sheet. WebView stays clipped beneath UI.
- Support WebView fullscreen video with an accessible exit and Android Back.
  Keep fullscreen on rotation. A short app switch pauses video in place.
  Release the custom view on exit, tab change or session revocation.
- Default URL drafts and schemeless input to HTTP; preserve explicitly entered HTTPS.
  Host Web Access defaults to the short MagicDNS name. Open requests a new tab
  and waits for authenticated browser routing before loading.
- The tab sheet supports creating, selecting and closing tabs. Switching retains the
  live WebView and navigation history; inactive views pause. App navigation is hidden by default while viewing a page; Show/Hide app navigation
  sits below Close tab in the More menu and toggles it without leaving the page.
  The tab switcher is a plain icon, without a
  notification badge; its accessible label and sheet expose the tab count. Switching app sections
  detaches the browser UI but retains its pages, DOM, history and scroll state.
  Retain pages on short returns. Expiry or browser route revocation destroys
  the views and requires Go before loading again. Closing the last tab creates
  an uncounted landing-page draft. A fresh browser starts with no open tabs;
  count labels use localized singular/plural forms. Bookmarks/history persistence and downloads remain separate work.

### Launcher and launch screen

- Draw the white browser and terminal outlines in one transparent
  [foreground vector](app/src/main/res/drawable/ic_launcher_foreground.xml).
  Break the browser outline behind the terminal. Use a solid `#4A78EF`
  adaptive background without a baked-in mask, gradients or shadows.
- Keep the strokes inside the central 66 dp circle on the 108 dp grid.
  API 33+ uses the same foreground for themed icons.
- The launch screen uses only the transparent foreground on graphite `#0B0F14`,
  with matching system bars. Never display the opaque square launcher background
  here. Android 12+ receives the vector directly so the system can scale/mask it;
  older Android uses a centered 288 dp starting-window drawable. MainActivity
  switches to the ordinary app theme before creating its content.
- Native vector resources are the editable source; no macOS export or generated
  raster assets are required. The iOS Icon Composer files remain reference-only.


### System and keyboard insets

- The main, detached terminal and incoming share windows draw edge to edge.
  Compose paints the background behind both system bars. The activity sets
  icon contrast for the system theme. SSH and Herdr adapt it to the terminal
  palette and restore it on exit.
- Keep controls inside the union of system bars and display cutouts. The
  custom top bar adds safe top and side padding to its 56 dp height. Scaffold
  content consumes its padding once. Shared terminals apply the same insets
  directly. Each input surface handles its own keyboard insets.
- SSH settings applies IME padding outside its scrolling form. Focusing a
  password/passphrase must relocate the complete field above the keyboard;
  the Save action remains reachable by scrolling.


### Compact cards and main navigation

- Host action cards reserve the same two-line title slot and one-line subtitle
  slot, and fill their row height. Wrapped labels must not make an individual
  card taller than its neighbors.
- Main navigation uses a 64 dp content height (previously 80 dp), plus Android's
  navigation/gesture inset. Keep labels on one line and preserve touch targets.


### Settings menu alignment

- On the Settings root, show one edition row for the installed
  build, then Network (Tailnets, Local Proxy), SSH & sessions (SSH Keys,
  Terminal, Background & notifications) and App (File previews, App language,
  Version, About & legal). Play adds Feedback below App. Keep switches on
  child screens. Show debug controls last and only in debug builds.
- App language offers System default, English, Simplified Chinese and
  Traditional Chinese. Android 13+ shares the system app-language setting. Older
  versions use DataStore and a localized UI context without restarting sessions.
- Use `NovaGroupedCard` and `NovaActionRow` with inset dividers aligned to the
  text. Keep a fixed leading slot, a 20 dp feature icon and wrapping labels.
  Show a chevron for in-app destinations, an outward arrow for external
  links and one accessible switch target for the entire preference row.
- Terminal groups appearance and gestures, global SSH compression and
  integration behavior. Background & notifications separates session
  retention, service status and battery settings from alerts and permission.
  Opening this screen or enabling retention never requests alert permission.
- Back and Up return from Version to Settings, from Terminal appearance to
  Terminal and from packaged documents to About & legal. Restore the parent
  list position and keyboard focus. Preserve each tab's destination on tab changes.
- In the Play edition, Settings → Feedback groups two independent external
  actions. Open the Play listing for ratings and the email app for
  feedback. Keep both available to everyone, including Free and Pro users.
  Leave the Google Play review card unchanged and skip any sentiment survey.

### Tailnet details and versions

- Settings → Tailnets opens profile management. Details presents live status, local node name,
  DNS name, all tailnet addresses and its account. Values wrap and can be copied;
  an absent user profile is explicitly unavailable, never inferred from peers.
- Control server and logout/connect actions live inside Tailnet details and use
  the shared icon/menu layout. Back from Control server returns to details.
- Settings → Version shows the app version and build number from BuildConfig
  directly on the row. Open it to see both values and the upstream Tailscale
  version derived at build time from the pinned Go module.

Home uses Hosts/Sessions inner tabs. Connection details live in the top-right toolbar, using a progress indicator while starting and a semantic status tint with an accessible connection label. Signed-out Hosts provides a login introduction. Live peer counts use “Online: N Nodes”; there is no manual Refresh button.

First-run onboarding introduces the open-source Android app and its
libghostty terminal. Each page pairs a small window illustration with a
feature label, heading and three tips. The launcher mark identifies the
welcome page. Use blue for Hosts, green for SSH, purple for Herdr, cyan
for Remote Desktop and amber for Browser. The header wash, feature label
and current page indicator follow the feature color. Keep the main action
in brand blue and use the theme text colors for the tips. The illustrations
are decorative. Keep all instructions in the localized text. Wide
landscape windows place the tips beside the introduction. Content scrolls
independently above fixed controls and starts at the top on each page.
Skip on the welcome page and Get started on the final page both record
completion in DataStore. Sign-in remains an explicit action. Debug builds
provide a replay action in Settings.

Browser address editing places Clear above the field at the right. Clear produces an empty, focused field without changing the loaded page.

Host Web Access uses a bottom sheet with an editable URL, quick ports, and an explicit Open in browser action. The Home tailnet status toolbar button opens a details sheet so dismissing it preserves the current host pane.

Tailnet authentication replaces the setup form with a dedicated waiting view while sign-in completes. Browser sign-in offers Reopen sign-in browser; both methods offer Back to setup and a delayed troubleshooting hint. Controller-required device approval has its own heading and instructions. The setup form offers Browser sign-in and Auth key chips; key entry is masked, not saved, and cleared on submission.


## Final UI refinement (2026-11-11)

Primary actions use `NovaPrimaryButton`: the theme’s primary/onPrimary pair,
12 dp corners, and a minimum 48 dp touch target. Use `NovaSecondaryButton` for ordinary
form alternatives and the raised controls above for picker actions. Delete
and session-close confirmations use
`NovaDestructiveButton`, with a neutral outlined surface and red text. Never put
red text on a primary-color fill. Error foregrounds are `#B42329` in light mode
and `#FF8A8E` in dark mode so labels contrast with neutral cards and dialogs.
Navigation icons, list links and quiet dismissal controls retain their native
roles. Loading labels/icons inherit the same foreground color as their button.

Filter presets and custom groups share neutral rounded surfaces. Selection uses
primaryContainer/onPrimaryContainer plus a checkmark. The leading Hosts filter
entry stays in place. A filtered Hosts header omits the full control-server
subtitle, retains the active filter and compact profile/status control, and
returns to its normal presentation for All hosts. It never switches profiles.
The group sheet supports partial and expanded presentation, with a fixed heading
and scrolling content.

Add Host and Pro use a shared rounded modal sheet with a drag handle and a
large height bounded to 90% of the screen, leaving the background visible.
Add Host keeps Cancel at the left and Save at the right of a padded fixed footer;
only its form scrolls. Sheet dragging is disabled for this editor so edge scrolls
cannot pull the modal and rebound. Cancel, Back and backdrop dismissal remain.
Pro keeps its scrolling content above fixed footer actions and retains sheet dragging.
The keyboard can expand the host sheet within the remaining available space.

Settings uses stable feature colors: network green/teal, terminal blue,
appearance violet, Files amber, support gold, and informational/neutral About
icons. Light and dark roles are paired; status colors still indicate real state.

Browser starts with a compact address card, explicit Go, recent sites and
Favorites/History entries. Its address editor provides scheme selection
and local suggestions; typing never navigates. Favorite and history repositories
are profile-scoped, encrypted, and excluded from backup. History retains the most
recent 200 distinct addresses; favorites survive history clearing. No external
favicon lookup or suggestion service is used. Loaded favicons are bounded to
32 × 32 pixels per tab.

Live browsing keeps a compact address/navigation area, an explicit app-navigation
reveal control, tabs and Find in Page. Returning within 30 seconds keeps the
same page and history. **Play audio in background** under Background &
notifications defaults to on. Users can turn it off to pause the active
tab's music when they leave the app.
Downloads, certificate exceptions and new upstream proxies are outside this UI
release.

The browser automatically uses its own authenticated proxy. Local Proxy settings
and notifications serve other apps. Starting, failed, disconnected and unsupported
states have specific feedback. Go is enabled only after the active profile's
browser proxy and WebView routing are ready.

Cursor-shape selectors use onSurface or onPrimaryContainer with a clear selected
border/checkmark. Their shape samples must stay legible in either app theme;
the full terminal preview retains the selected terminal theme's actual colors.

Herdr’s accessory follows terminal focus and software keyboard visibility,
including while Special Keys or Quick Keys replaces the IME.
A new terminal presentation
requests input once, respecting hardware keyboards; later background returns or
native navigation do not undo a deliberate dismissal. Back and Hide Keyboard
hide both, clear one-shot modifiers and return the full area to the terminal.
The top keyboard action reopens input when needed.

The five onboarding pages cover built-in Tailscale and direct hosts, SSH
and SFTP, Herdr Core and Remote, RustDesk Direct IP and private web apps.
Keep the Tailscale version in Settings. Keep the trusted network
guidance on the Remote Desktop page. English, Simplified Chinese and
Traditional Chinese share the same tour in both distributions.

Enabled action text contrast after this refinement: primary light 6.30:1,
primary dark 9.07:1; selected row light 8.57:1, dark 9.57:1; destructive text on
the neutral dialog surface light 5.41:1, dark 6.15:1. Ratios use the actual paired
theme colors.
