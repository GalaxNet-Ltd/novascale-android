// Copyright (C) 2026 NovaScale contributors. SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.remote

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SshSecurityTest {
    private val hybrid = "mlkem768x25519-sha256"
    private val classic = "curve25519-sha256"
    private val host = "SHA256:" + "a".repeat(43)
    private fun event(name: String = hybrid, rekeys: Int = 0) = JSONObject()
        .put("version", 1).put("kex", name).put("initialKex", hybrid)
        .put("strictKex", rekeys == 0).put("rekeyCount", rekeys)
        .put("hostFingerprint", host).put("hostKeyAlgorithm", "ssh-ed25519")
        .put("clientCipher", "aes256-gcm@openssh.com").put("serverCipher", "aes128-ctr")
        .put("serverMac", "hmac-sha2-256")

    @Test fun onlyExactSupportedNamesArePositive() {
        for (name in listOf(hybrid, "mlkem1024nistp384-sha384", "mlkem768nistp256-sha256",
            "sntrup761x25519-sha512", "sntrup761x25519-sha512@openssh.com")) {
            assertEquals(SshExchange.HYBRID, SshSecurity.authenticated(8, event(name)).exchange)
        }
        for (name in listOf("", "ssh-mldsa44-ed25519", "ML-KEM-768", "x$hybrid", "$hybrid-x", "$hybrid\n")) {
            assertEquals(SshExchange.UNCONFIRMED, SshSecurity.authenticated(8, event(name)).exchange)
        }
        for (bad in listOf(null, JSONObject(), event().put("version", 2), event().put("hostFingerprint", ""))) {
            assertEquals(SshExchange.UNCONFIRMED, SshSecurity.authenticated(8, bad).exchange)
        }
    }

    @Test fun rekeysPreserveInitialEvidenceAndCannotCrossSessions() {
        val initial = SshSecurity.authenticated(8, event())
        val next = initial.rekey(8, event(classic, 3))
        assertEquals(SshExchange.CLASSICAL, next.exchange)
        assertEquals(hybrid, next.initialKex)
        assertEquals(true, next.strictKex)
        assertEquals(3L, next.rekeyCount)
        assertSame(next, next.rekey(8, event(hybrid, 2)))
        assertSame(next, next.rekey(9, event(hybrid, 4)))
        val unknown = initial.rekey(8, null)
        assertEquals(SshExchange.UNCONFIRMED, unknown.exchange)
        assertTrue(unknown.clientCipher.isBlank())
        assertEquals(next, unknown.rekey(8, event(classic, 3)))
        val recovered = SshSecurity.authenticated(8, null).rekey(8, event(classic, 3))
        assertEquals(SshExchange.CLASSICAL, recovered.exchange)
        assertEquals(host, recovered.hostFingerprint)
        assertEquals(SshExchange.UNCONFIRMED, initial.rekey(8, event(hybrid, 5)
            .put("hostFingerprint", "SHA256:" + "b".repeat(43))).exchange)
        assertEquals(SshExchange.HYBRID, next.rekey(8, event(hybrid, 6)).exchange)
    }

    @Test fun integrityUsesNegotiatedCipherInEachDirection() {
        val info = SshSecurity.authenticated(5, event())
        assertEquals("AEAD", sshIntegrity(info.clientCipher, info.clientMac))
        assertEquals("hmac-sha2-256", sshIntegrity(info.serverCipher, info.serverMac))
    }

    @Test fun compressionDefaultsOnAndCanChangeWithoutChangingHostOrAuthentication() {
        val host = RemoteConnectionConfig(host = "host", username = "fixture")
        val defaults = JSONObject(host.request(null).toJson())
        assertTrue(defaults.getBoolean("compression"))
        val disabled = host.request(null, compression = false)
        val terminal = disabled.withTerminal(800, 1, null)
        assertFalse(JSONObject(disabled.toJson()).getBoolean("compression"))
        assertFalse(JSONObject(terminal.toJson()).getBoolean("compression"))
        assertEquals(500, terminal.columns)
        assertEquals(5, terminal.rows)
        assertEquals(disabled.authentication, terminal.authentication)
        assertTrue(host.request(null).compression)
    }

    @Test fun managedRequestContainsOnlyPublicAuthenticationMetadata() {
        val config = RemoteConnectionConfig(host = "host", username = "test",
            authenticationKind = AuthenticationKind.PRIVATE_KEY, savedKey = SshKeyRef("local-id", host))
        val request = JSONObject(config.request(null).toJson())
        val auth = request.getJSONObject("authentication")
        assertEquals(2, auth.length())
        assertEquals("managed_key", auth.getString("type"))
        assertEquals(host, auth.getString("fingerprint"))
        assertFalse(request.toString().contains("local-id"))
        assertNotNull(config.copy(privateKey = "conflicting-inline").validate())
        assertNotNull(config.copy(passphrase = "conflicting-passphrase").validate())
        assertNotNull(config.copy(password = "conflicting-password").validate())
    }
}
