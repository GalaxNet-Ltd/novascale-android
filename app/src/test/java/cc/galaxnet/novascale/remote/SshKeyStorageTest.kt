// Copyright (C) 2026 NovaScale contributors. SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.remote

import org.junit.Assert.*
import org.junit.Test

class SshKeyStorageTest {
    private val blob = "AAAAC3NzaC1lZDI1NTE5AAAAIAABAgMEBQYHCAkKCwwNDg8QERITFBUWFxgZGhscHR4f"
    private val line = "ssh-ed25519 $blob"
    private val fingerprint = "SHA256:ZkAslGjFiUHdGf/WUL8rQvkib4PTvQatUV0OUQSncCA"

    @Test fun displayedPublicKeyMustBeCanonicalAndMatchItsMetadata() {
        assertTrue(validPublicKey("ssh-ed25519", line, fingerprint))
        assertFalse(validPublicKey("ssh-ed25519", line, "SHA256:other"))
        assertFalse(validPublicKey("ssh-rsa", "ssh-rsa $blob", fingerprint))
        assertFalse(validPublicKey("ssh-ed25519", "$line comment", fingerprint))
        assertFalse(validPublicKey("ssh-ed25519", "$line\n$line", fingerprint))
        assertFalse(validPublicKey("ssh-ed25519", "ssh-ed25519 ?", fingerprint))
        assertFalse(validPublicKey("ssh-ed25519", "ssh-ed25519 AAAA", fingerprint))
    }

    @Test fun discardedPreviewErasesItsBytesAndCannotBeSaved() {
        val material = byteArrayOf(1, 2, 3)
        val preview = SshKeyPreview("ssh-ed25519", fingerprint, line, null, material)
        preview.close()
        preview.close()
        assertArrayEquals(ByteArray(3), material)
        assertTrue(runCatching { preview.withMaterial { } }.isFailure)
    }

    @Test fun deletionConfirmationDependsOnIdentityEvenWithMatchingNames() {
        val first = SshKeyUsage(mapOf("profile-one/peer" to "Dev"), false)
        val second = SshKeyUsage(mapOf("profile-two/peer" to "Dev"), false)
        assertEquals(first.hosts, second.hosts)
        assertNotEquals(first, second)
        assertNotEquals(first, first.copy(incomplete = true))
    }
}
