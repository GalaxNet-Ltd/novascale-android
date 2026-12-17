// Copyright (C) 2026 NovaScale contributors. SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.remote

import org.json.JSONObject

internal enum class SshExchange { HYBRID, CLASSICAL, UNCONFIRMED }

/** Only exact negotiated names count. Never infer SSH protection from the route or a signing key. */
internal fun sshExchange(name: String): SshExchange = when (name) {
    "mlkem1024nistp384-sha384", "mlkem768x25519-sha256", "mlkem768nistp256-sha256",
    "sntrup761x25519-sha512", "sntrup761x25519-sha512@openssh.com" -> SshExchange.HYBRID
    "curve25519-sha256", "curve25519-sha256@libssh.org", "diffie-hellman-group-exchange-sha256",
    "diffie-hellman-group14-sha256", "diffie-hellman-group15-sha512", "diffie-hellman-group16-sha512",
    "diffie-hellman-group17-sha512", "diffie-hellman-group18-sha512" -> SshExchange.CLASSICAL
    else -> SshExchange.UNCONFIRMED
}

internal data class SshSecurity(
    val sessionId: Long,
    val kex: String = "",
    val initialKex: String = "",
    val hostKeyAlgorithm: String = "",
    val hostFingerprint: String = "",
    val clientCipher: String = "",
    val serverCipher: String = "",
    val clientMac: String = "",
    val serverMac: String = "",
    val clientCompression: String = "",
    val serverCompression: String = "",
    val strictKex: Boolean? = null,
    val rekeyCount: Long = 0,
) {
    val exchange get() = sshExchange(kex)

    /** A dropped intermediate rekey must not hide a later result. Older events cannot undo it. */
    fun rekey(id: Long, payload: JSONObject?): SshSecurity {
        if (id != sessionId) return this
        val next = authenticated(id, payload)
        if (next.rekeyCount in 1..rekeyCount) return this
        if (next.rekeyCount <= 0L ||
            (hostFingerprint.isNotEmpty() && next.hostFingerprint != hostFingerprint) ||
            (initialKex.isNotEmpty() && next.initialKex != initialKex)
        ) {
            // None of the previous cipher details can describe a malformed new exchange.
            return SshSecurity(id, initialKex = initialKex, hostFingerprint = hostFingerprint,
                strictKex = strictKex, rekeyCount = maxOf(rekeyCount, next.rekeyCount))
        }
        return next.copy(strictKex = strictKex ?: next.strictKex)
    }

    companion object {
        private val wireName = Regex("[A-Za-z0-9._+/@-]{1,128}")
        private val fingerprint = Regex("SHA256:[A-Za-z0-9+/]{43}")

        fun authenticated(id: Long, payload: JSONObject?): SshSecurity {
            if (payload?.optInt("version") != 1) return SshSecurity(id)
            fun name(key: String) = (payload.opt(key) as? String)?.takeIf(wireName::matches).orEmpty()
            val host = (payload.opt("hostFingerprint") as? String)?.takeIf(fingerprint::matches)
                ?: return SshSecurity(id)
            return SshSecurity(
                id, name("kex"), name("initialKex"), name("hostKeyAlgorithm"), host,
                name("clientCipher"), name("serverCipher"), name("clientMac"), name("serverMac"),
                name("clientCompression"), name("serverCompression"), payload.opt("strictKex") as? Boolean,
                payload.optLong("rekeyCount").coerceAtLeast(0),
            )
        }
    }
}

internal fun sshIntegrity(cipher: String, mac: String) = when (cipher) {
    "chacha20-poly1305@openssh.com", "aes256-gcm@openssh.com", "aes128-gcm@openssh.com" -> "AEAD"
    else -> mac
}
