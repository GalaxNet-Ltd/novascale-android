// Copyright (C) 2026 NovaScale contributors. SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.remote

import cc.galaxnet.novascale.nativecore.NativeCore
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import org.json.JSONObject

internal const val SSH_KEY_LIMIT = 256 * 1024

internal class SshKeyImportException(val status: String) : Exception("SSH key import failed")
internal class SshKeyUnavailableException : Exception("Saved SSH key unavailable")

internal data class SshKeyRef(val id: String, val fingerprint: String)

internal data class SshKeyInfo(
    val id: String,
    val label: String,
    val algorithm: String,
    val fingerprint: String,
    val publicKey: String,
    val createdAt: Long,
    val available: Boolean = true,
) {
    val ref get() = SshKeyRef(id, fingerprint)
}

/** Owned by the import operation only. Views receive the public fields, never the bytes. */
internal class SshKeyPreview(
    val algorithm: String,
    val fingerprint: String,
    val publicKey: String,
    val existing: SshKeyInfo?,
    private var material: ByteArray?,
) : AutoCloseable {
    @Synchronized
    internal fun <T> withMaterial(action: (ByteArray) -> T): T = action(checkNotNull(material))

    @Synchronized
    override fun close() {
        material?.fill(0)
        material = null
    }
}

/** Verify the public line independently of its display metadata before it can be copied. */
internal fun validPublicKey(algorithm: String, publicKey: String, fingerprint: String): Boolean {
    when (algorithm) {
        "ssh-ed25519", "ecdsa-sha2-nistp256", "ecdsa-sha2-nistp384", "ecdsa-sha2-nistp521", "ssh-rsa" -> Unit
        else -> return false
    }
    if (publicKey.length !in 1..SSH_KEY_LIMIT || !publicKey.startsWith("$algorithm ")) return false
    val encoded = publicKey.substringAfter(' ')
    val blob = try {
        Base64.getDecoder().decode(encoded)
    } catch (_: IllegalArgumentException) {
        return false
    }
    val wire = algorithm.toByteArray()
    if (blob.size <= wire.size + 4 || ByteBuffer.wrap(blob).int != wire.size ||
        !blob.copyOfRange(4, 4 + wire.size).contentEquals(wire) ||
        Base64.getEncoder().encodeToString(blob) != encoded) return false
    val digest = MessageDigest.getInstance("SHA-256").digest(blob)
    return fingerprint == "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
}

/** Wire v1: big-endian JSON length, public metadata, then binary private material. */
internal fun prepareSshKey(
    algorithm: String,
    input: ByteArray,
    passphrase: ByteArray,
    duplicate: (String) -> SshKeyInfo?,
): SshKeyPreview {
    if (input.size > SSH_KEY_LIMIT || passphrase.size > SSH_KEY_LIMIT) throw SshKeyImportException("too_expensive")
    val result = NativeCore.nativeSshKey(algorithm, input, passphrase)
    try {
        check(result.size >= 4)
        val length = ByteBuffer.wrap(result).int
        check(length in 1..minOf(result.size - 4, SSH_KEY_LIMIT))
        val metadata = JSONObject(String(result, 4, length, Charsets.UTF_8))
        check(metadata.getInt("version") == 1)
        val status = metadata.getString("status")
        if (status != "ok") throw SshKeyImportException(status)
        val publicKey = metadata.getString("publicKey")
        val fingerprint = metadata.getString("fingerprint")
        val type = metadata.getString("algorithm")
        check(validPublicKey(type, publicKey, fingerprint))
        val start = length + 4
        check(result.size - start in 1..SSH_KEY_LIMIT)
        val existing = duplicate(publicKey)
        return SshKeyPreview(type, fingerprint, publicKey, existing,
            if (existing == null) result.copyOfRange(start, result.size) else null)
    } finally {
        result.fill(0)
    }
}
