# Tailscale source record

NovaScale embeds Tailscale through its own Go package in
`native/nova-tailnet-go`. It does not use the separate
`tailscale/libtailscale` project.

## Pinned module

- Source: <https://github.com/tailscale/tailscale>
- Module: [`tailscale.com v1.106.5`](https://github.com/tailscale/tailscale/releases/tag/v1.106.5) (stable release verified 2026-12-15)
- Tag commit: `9427c4b5d01e9f0374794cfa58dd3afd987f617a`
- Module checksum: `h1:gdgv24eEpaeoQ2ci/7XSUnz8lOBNN0Up/dxq5C3yo0s=`
- go.mod checksum: `h1:6EuGRqNJEPb8kqgFOFPWRc+/kOBZBMjOl/ita8NATWo=`
- NovaScale compiler: standard Go `1.27.4`, pinned in `native/nova-tailnet-go/go.toolchain`
- Upstream Tailscale compiler-fork reference: `ee691292343f9e120054d09de48b27f42af2af6c` from the release's `go.toolchain.rev`
- AAR build: `ts_omit_cachenetmap`, `android/arm64,android/amd64`, API 28, external linking with `max-page-size=16384`
- Generated compiler/module/input/AAR checksums: `app/libs/nova-tailnet.aar.buildinfo.txt`, emitted by `scripts/build-tailnet-aar.sh`
- License: BSD-3-Clause, see `LICENSE.tailscale`
- Use: `tsnet.Server`, LocalAPI/IPN state, peer discovery, and tailnet dialing
- Modifications: none to upstream module source

The module is resolved by Go modules and is not vendored in this repository.
`go.mod` and `go.sum` are the release inputs.

The release uses [Tailscale's WireGuard Go implementation](https://github.com/tailscale/wireguard-go/tree/5d2f71d368893e2a40c8e58ebedce5ebc42d0d00)
at `v0.0.0-20261204003109-5d2f71d36889` (MIT, see `LICENSE.wireguard-go`).
Only the current [peer protocol](https://pkg.go.dev/tailscale.com@v1.106.5/ipn/ipnstate#PeerStatus)
can identify the handshake. A disco ping can succeed without a current
WireGuard session. Historical protocol values are excluded.

## Android integration reference

- Source: <https://github.com/tailscale/tailscale-android>
- Reference commit: `0f542bd8cd40668cf751402e0ea8b1936cc34699`
- License: BSD-3-Clause; see `LICENSE`
- Studied files:
  - `Makefile`
  - `android/src/main/java/com/tailscale/ipn/App.kt`
  - `android/src/main/java/com/tailscale/ipn/NetworkChangeCallback.kt`
  - `libtailscale/interfaces.go`
  - `libtailscale/ifaceparse/ifaceparse.go`

NovaScale independently owns its small gomobile API and uses the public
`tsnet` API rather than copying the official VPN backend. The network-interface
JSON schema and conversion approach in these NovaScale files are adapted from
the reference above:

- `app/src/main/java/cc/galaxnet/novascale/tailnet/AndroidNetworkInterfaces.kt`
- `native/nova-tailnet-go/interfaces.go`

NovaScale's version caches Android's public `NetworkInterface` snapshot on the
Go side, updates it on non-VPN connectivity callbacks, and omits all device VPN,
DNS, policy, and hardware-attestation integration. Source headers and this
record preserve the upstream attribution.

## Update verification

When updating Tailscale:

1. Select an official stable even-minor release and record its tag commit and
   Go checksums here.
2. Run Go tests and regenerate the AAR for `android/arm64` and
   `android/amd64`.
3. Verify 16 KiB ELF segment alignment and APK packaging.
4. Smoke-test fresh interactive login, persisted login, peer discovery,
   tailnet dialing, network changes, logout, and custom control URLs on device.
5. Compare Ping with the current WireGuard session on hybrid and classic
   peers while sending traffic. Confirm that an idle session, a failed ping
   or a missing status cannot report a hybrid handshake.
