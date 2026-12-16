# simdutf acceleration

- Upstream: https://github.com/simdutf/simdutf
- Version: 9.0.0, vendored by libghostty-vt 1.1.0 at
  `58deb5fb92503433c9da25047f9e7932b0ef1a2c`, `pkg/simdutf/vendor/`.
- The vendored source is covered by Ghostty's immutable package hash
  `ghostty-1.4.1-dev-5UdBC9VIsAXr_WTePhvqdPvkznxtDut6pE0flQdofJ-u`.
- License: MIT (upstream offers Apache-2.0 OR MIT). The selected upstream
  `LICENSE-MIT` is retained verbatim and included in the app's third-party notices.

Ghostty's pinned `pkg/simdutf` build enables `SIMDUTF_NO_LIBCXX` for its Base64
helpers, including Kitty image payload decoding. NovaScale uses that build
unchanged, linked statically into the native core. No simdutf source is copied
or patched by NovaScale.
