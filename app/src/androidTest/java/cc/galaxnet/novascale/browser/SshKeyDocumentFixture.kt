// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.util.Base64
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityOptionsCompat
import androidx.core.content.FileProvider
import java.io.File
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** Serve only an ephemeral encrypted file through the test app's private content provider. */
internal class SshKeyDocumentFixture(context: Context) : ActivityResultRegistryOwner, AutoCloseable {
    val passphrase = UUID.randomUUID().toString()
    private val file = File(context.cacheDir, "sftp-previews/" + UUID.randomUUID())
    private val uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
    var launches = 0
        private set

    init {
        file.parentFile!!.mkdirs()
        file.writeText(encryptedFixture(passphrase))
    }

    override val activityResultRegistry: ActivityResultRegistry = object : ActivityResultRegistry() {
        override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
            check(contract is ActivityResultContracts.OpenDocument && (input as Array<*>).single() == "*/*")
            launches++
            if (launches == 1) dispatchResult(requestCode, Activity.RESULT_CANCELED, null)
            else dispatchResult(requestCode, Activity.RESULT_OK, Intent().setData(uri))
        }
    }

    override fun close() {
        check(file.delete() || !file.exists())
    }

    // Build a PKCS#8 EncryptedPrivateKeyInfo with the same PBES2 parameters as an OpenSSL export.
    // Android's stock providers expose the primitives but do not all encode PBES2 parameters.
    private fun encryptedFixture(passphrase: String): String {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val kdf = PBEKeySpec(passphrase.toCharArray(), salt, 2048, 256)
        val secret = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(kdf).encoded
        } finally { kdf.clearPassword() }
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        try {
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(secret, "AES"))
        } finally { secret.fill(0) }
        val plain = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().private.encoded
        val encrypted = try { cipher.doFinal(plain) } finally { plain.fill(0) }
        fun der(tag: Int, bytes: ByteArray): ByteArray {
            val length = bytes.size
            val prefix = if (length < 128) byteArrayOf(length.toByte())
                else byteArrayOf(0x82.toByte(), (length shr 8).toByte(), length.toByte())
            return byteArrayOf(tag.toByte()) + prefix + bytes
        }
        fun sequence(bytes: ByteArray) = der(0x30, bytes)
        fun oid(hex: String) = der(6, hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
        val hmacSha256 = sequence(oid("2a864886f70d0209") + byteArrayOf(5, 0))
        val pbkdf2 = sequence(oid("2a864886f70d01050c") +
            sequence(der(4, salt) + der(2, byteArrayOf(8, 0)) + hmacSha256))
        val aes256Cbc = sequence(oid("60864801650304012a") + der(4, cipher.iv))
        val pbes2 = sequence(oid("2a864886f70d01050d") + sequence(pbkdf2 + aes256Cbc))
        val body = Base64.encodeToString(sequence(pbes2 + der(4, encrypted)), Base64.NO_WRAP).chunked(64).joinToString("\n")
        return "-----BEGIN ENCRYPTED PRIVATE KEY-----\n$body\n-----END ENCRYPTED PRIVATE KEY-----\n"
    }
}
