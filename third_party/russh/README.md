# Russh source record

NovaScale uses Russh for SSH and russh-sftp for SFTP. Cargo resolves the upstream
crates without local patches. [Cargo.lock](../../native/nova-core-rust/Cargo.lock)
pins the full dependency tree. Each source link below uses the commit recorded
in the crate's `.cargo_vcs_info.json`.

## Pinned crates

| Crate | Source commit | Crate archive SHA-256 |
| --- | --- | --- |
| [`russh 0.66.2`](https://crates.io/crates/russh/0.66.2) | [`783e717f416b`](https://github.com/warp-tech/russh/tree/783e717f416b0d57b4d85ffb64de6853fb519634) | `25af06e8bdcf60aef54e1aae1f26aa586eabdd7692c5167e15f7d5906c9963ec` |
| [`russh-cryptovec 0.66.2`](https://crates.io/crates/russh-cryptovec/0.66.2) | [`783e717f416b`](https://github.com/warp-tech/russh/tree/783e717f416b0d57b4d85ffb64de6853fb519634) | `d5f36f9894959e0e6a49b09c20acbb77edcf651d34640925c934bd21ff1b13d6` |
| [`russh-util 0.66.0`](https://crates.io/crates/russh-util/0.66.0) | [`407355ec6e96`](https://github.com/warp-tech/russh/tree/407355ec6e961934e35c0da37ba3a14cf3a40068) | `39f57502a1b07a682f5591d8b3d89cccbd88c7d0984cc777d5f12295cad55603` |
| [`russh-sftp 2.3.0`](https://crates.io/crates/russh-sftp/2.3.0) | [`dcc0c06a2aa1`](https://github.com/AspectUnk/russh-sftp/tree/dcc0c06a2aa14da96fb453f05b530c8fffba1b1a) | `9ed8949eca4163c18a8f59ff96d32cf61e9c13b9735e21ef32b3907f4aafa1a9` |
| [`ssh-key 0.7.0`](https://crates.io/crates/ssh-key/0.7.0) | [`665e6e96d430`](https://github.com/RustCrypto/SSH/tree/665e6e96d43032b3e35e44d2633c97ebaf76f473) | `f6bea0e1abf950d9a4512167530a3610fedd97c2c818ef5e14063ee2a4655a27` |
| [`pkcs8 0.11.0`](https://crates.io/crates/pkcs8/0.11.0) | [`a582243775ec`](https://github.com/RustCrypto/formats/tree/a582243775ec15a53ac1797b679e63344d0104d1) | `451913da69c775a56034ea8d9003d27ee8948e12443eae7c038ba100a4f21cb7` |
| [`rand 0.10.2`](https://crates.io/crates/rand/0.10.2) | [`1540ea327e8b`](https://github.com/rust-random/rand/tree/1540ea327e8beaf0694ea64f6d9eb8eaadd47bd5) | `c7f5fa3a058cd35567ef9bfa5e75732bee0f9e4c55fa90477bef2dfcdbc4be80` |
| [`ml-kem 0.3.2`](https://crates.io/crates/ml-kem/0.3.2) | [`440768245bba`](https://github.com/RustCrypto/KEMs/tree/440768245bba59784b504269cb3087a6c21af45c) | `5e15f3e5b957493873e396a66914e83e616b6afe335cdef7efe5c6e1216aba66` |
| [`sntrup-kem 0.1.0-rc.0`](https://crates.io/crates/sntrup-kem/0.1.0-rc.0) | [`830b93975437`](https://github.com/RustCrypto/KEMs/tree/830b93975437cbb58646e106b2128e9c0da23e5e) | `86b48594a12d974c3918201c617b839e60a0a493fbc19a137047972b3fca5ff0` |
| [`flate2 1.1.10`](https://crates.io/crates/flate2/1.1.10) | [`ed93d4fc60ea`](https://github.com/rust-lang/flate2-rs/tree/ed93d4fc60eaf876c6aded741bf992d524551930) | `6e634e2e0ebac1ee034020da1ca582e17ffe4e0f5e985823721e168928136dcb` |
| [`crc32fast 1.5.4`](https://crates.io/crates/crc32fast/1.5.4) | [`118796a864d4`](https://github.com/srijs/rust-crc32fast/tree/118796a864d40beed113e887522531d5474b8abc) | `5f97d3416d5337d15c4b0d78c8c91df922ca143f57ec20e2d1c188333047ef04` |
| [`miniz_oxide 0.9.1`](https://crates.io/crates/miniz_oxide/0.9.1) | [`4e582392df3a`](https://github.com/Frommi/miniz_oxide/tree/4e582392df3a739d2b0dfd2c537dc33e8942be38) | `b63fbc4a50860e98e7b2aa7804ded1db5cbc3aff9193adaff57a6931bf7c4b4c` |
| [`adler2 2.0.1`](https://crates.io/crates/adler2/2.0.1) | [`89a031a0f42e`](https://github.com/oyvindln/adler2/tree/89a031a0f42eeff31c70dc598b398cbf31f1680f) | `320119579fcad9c21884f5c4861d16174d0e06250625266f50fe6898340abefa` |
| [`simd-adler32 0.3.10`](https://crates.io/crates/simd-adler32/0.3.10) | [`d93164f98d7f`](https://github.com/mcountryman/simd-adler32/tree/d93164f98d7fe2daf883f2e1bec82778dd26199a) | `3a219298ac11a56ea9a6d2120044824d6f01aeb034955e7af7bc16858527deea` |

Russh, russh-cryptovec, russh-util and russh-sftp use Apache-2.0. The RustCrypto
and rand crates listed above offer Apache-2.0 or MIT. NovaScale uses the
[Apache-2.0 license](LICENSE) for those crates and for flate2, crc32fast,
miniz_oxide and adler2. The [MIT license for simd-adler32](LICENSE-simd-adler32.md)
is also included in the app notices. The [ring 0.17.14 license
notices](../../THIRD_PARTY_NOTICES.md#ring-01714) cover its Apache-2.0 and ISC
components.

## Integration

The [manifest](../../native/nova-core-rust/Cargo.toml) disables Russh defaults
and enables `ring`, `flate2`, `key-rsa`, `key-ecdsa`, `key-encryption`, `cipher-aes-ctr`,
`cipher-aes-gcm`, `kex-dh`, `kex-mlkem`, `kex-mlkem-nistp` and `kex-sntrup`.
ML-DSA signing remains disabled. Rust 1.89 is the minimum verified toolchain
for the locked host build.

The Android builds use flate2 with the Rust miniz_oxide backend on both ABIs.
The client offers delayed `zlib@openssh.com` (called `ZLIB_LEGACY` in this
version of Russh) followed by `none`. Disabling compression offers only `none`.
The client never offers immediate `zlib`.

The [client adapter](../../native/nova-core-rust/src/session.rs) consumes a
one-shot stream descriptor, calls `russh::client::connect_stream` and enforces
the same host key check across terminal, SFTP and Herdr sessions. The
[key adapter](../../native/nova-core-rust/src/ssh_keys.rs) generates and
validates user identities. Managed private keys cross JNI as byte arrays.
[Connection security events](../../native/nova-core-rust/src/ssh_security.rs)
report the negotiated algorithms and verified host fingerprint after
authentication and on subsequent exchanges.

## SNTRUP review

Russh uses RustCrypto's prerelease `sntrup-kem 0.1.0-rc.0` with `force-scalar`
on both Android ABIs. The [upstream warning](https://github.com/RustCrypto/KEMs/tree/830b93975437cbb58646e106b2128e9c0da23e5e/sntrup-kem#warnings)
states that this implementation has had no security audit. The policy prefers
all three ML-KEM hybrids, followed by both SNTRUP761/X25519 names for compatible
servers, then Curve25519 and SHA-2 Diffie-Hellman in the same negotiation.

The release builds included approximately 31 KiB of ARM64 and 39 KiB of x86_64
code in symbols named for SNTRUP, measured by summing unique text addresses with
`nm -S`. This estimate excludes inlined code, shared helpers and data. Repeat
size, latency and memory checks on target devices before release. Review the
prerelease pin and audit status on each dependency update.

## Verification

Run the following from `native/nova-core-rust` with the locked dependencies.

```sh
cargo +1.89.0 check --locked
cargo tree --locked -e features -p russh
cargo test --locked
cargo test --locked ssh_ -- --include-ignored --test-threads=2
python3 ../../scripts/test-ssh-shell.py --host
```

The ordinary Rust tests exercise all five hybrids, Curve25519, mixed offers,
forced rekeys, pin failures and managed authentication over private socket
pairs. The optional interoperability tests require OpenSSL, ssh-keygen and a
non-root account with `/usr/bin/sshd` supporting the selected algorithms. They
use disposable identities and inetd mode without a listening socket. OpenSSH
10.6p1 verified ML-KEM with X25519 and P-256, both SNTRUP names and Curve25519.
The OpenSSH checks send data with delayed compression before and after rekey.
The isolated Russh server covers ML-KEM with P-384 and uncompressed fallback.

For Android, rebuild both ABIs with the project NDK, inspect 16 KiB ELF and
archive alignment, and exercise none, password and private-key authentication,
host-key first use and changes, PTY resize, cancellation and SFTP transfers.
