// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.remote

import java.io.ByteArrayInputStream
import org.junit.Assert.*
import org.junit.Test

class SshKeyEditorTest {
    @Test
    fun fileLimitAppliesEvenWithoutLengthOrSingleRead() {
        val target = ByteArray(SSH_KEY_LIMIT + 1)
        fun stream(size: Int) = object : ByteArrayInputStream(ByteArray(size) { it.toByte() }) {
            override fun available() = 0
            override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, 173))
        }
        assertEquals(0, readSshKeyInput(stream(0), target))
        assertEquals(SSH_KEY_LIMIT, readSshKeyInput(stream(SSH_KEY_LIMIT), target))
        assertEquals((-1).toByte(), target[SSH_KEY_LIMIT - 1])
        val blocked = assertThrows(SshKeyImportException::class.java) {
            readSshKeyInput(stream(SSH_KEY_LIMIT + 1), target)
        }
        assertEquals("too_large", blocked.status)
    }

    @Test
    fun keyChoiceOnlyChangesDraftCredentials() {
        val key = SshKeyInfo("identity", "Fixture", "ssh-ed25519", "SHA256:fixture", "public", 1)
        val draft = RemoteConnectionConfig(
            host = "example.org", username = "fixture", tailnetProfileId = "profile",
            authenticationKind = AuthenticationKind.PASSWORD,
            privateKey = "old", password = "old", passphrase = "old",
        )
        val result = draft.selectKey(key)
        assertEquals(draft.copy(
            authenticationKind = AuthenticationKind.PRIVATE_KEY,
            privateKey = "", passphrase = "", password = "", savedKey = key.ref,
        ), result)
        assertEquals(null, result.validate())
        assertThrows(IllegalArgumentException::class.java) { draft.selectKey(key.copy(available = false)) }
    }

    @Test
    fun labelsAreLocalPrintableNames() {
        assertTrue(validKeyLabel("个人主机 🔑"))
        assertTrue(validKeyLabel("x".repeat(128)))
        for (invalid in listOf("", " ", "too\nlong", "control\u0000", "x".repeat(129))) {
            assertFalse(validKeyLabel(invalid))
        }
        assertEquals("ECDSA P-384", keyAlgorithmName("ecdsa-sha2-nistp384"))
        assertEquals("Ed25519", keyAlgorithmName("ssh-ed25519"))
        assertEquals("RSA", keyAlgorithmName("ssh-rsa"))
    }
}
