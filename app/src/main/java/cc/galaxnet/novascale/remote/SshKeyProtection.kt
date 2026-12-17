// Copyright (C) 2026 NovaScale contributors. SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.remote

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** One independent, non-exportable wrapping key per record. Calls are serialized on IO. */
internal class SshKeyProtection {
    private val store by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }

    fun present(id: String): Boolean = store.containsAlias(alias(id))

    fun remove(id: String) {
        val alias = alias(id)
        if (store.containsAlias(alias)) store.deleteEntry(alias)
        check(!store.containsAlias(alias))
    }

    /** Only called for a freshly journaled UUID. Reads must never create or replace an alias. */
    fun seal(row: SshKeyEntity, material: ByteArray): Pair<ByteArray, ByteArray> {
        check(row.state == "creating" && !present(row.id))
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(alias(row.id), KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, generator.generateKey())
        cipher.updateAAD(identity(row))
        val ciphertext = cipher.doFinal(material)
        val iv = cipher.iv
        val verification = decrypt(row, iv, ciphertext)
        try {
            check(MessageDigest.isEqual(material, verification))
        } finally {
            verification.fill(0)
        }
        return iv to ciphertext
    }

    fun decrypt(row: SshKeyEntity): ByteArray = decrypt(row, row.iv, row.ciphertext)

    private fun decrypt(row: SshKeyEntity, iv: ByteArray, ciphertext: ByteArray): ByteArray {
        check(iv.size == 12 && ciphertext.size in 17..(SSH_KEY_LIMIT + 16))
        val key = store.getKey(alias(row.id), null) as? SecretKey ?: throw SshKeyUnavailableException()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        cipher.updateAAD(identity(row))
        return cipher.doFinal(ciphertext)
    }

    private fun identity(row: SshKeyEntity) =
        "novascale.ssh-key.v1|${row.id}|${row.algorithm}|${row.fingerprint}".toByteArray()

    companion object {
        fun alias(id: String): String {
            require(UUID.fromString(id).toString() == id)
            return "novascale.ssh-key.v1.$id"
        }
    }
}
