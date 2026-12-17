/*
 * NovaScale for Android
 * Copyright (C) 2026 NovaScale contributors
 *
 * SPDX-License-Identifier: Apache-2.0
 */
package cc.galaxnet.novascale.remote

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.annotation.StringRes
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.nativecore.NativeSessionRequest
import cc.galaxnet.novascale.nativecore.ShellOptions
import cc.galaxnet.novascale.nativecore.SshAuthentication
import cc.galaxnet.novascale.ui.UiText
import cc.galaxnet.novascale.ui.uiText
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONObject

internal enum class AuthenticationKind(@StringRes val labelRes: Int) {
    NONE(R.string.auth_none_tailscale),
    PASSWORD(R.string.auth_password),
    PRIVATE_KEY(R.string.auth_private_key),
}

internal enum class SshTransport { TAILNET, DIRECT }

internal data class RemoteConnectionConfig(
    val host: String = "",
    val transport: SshTransport = SshTransport.TAILNET,
    val tailnetProfileId: String? = null,
    val port: String = "22",
    val username: String = "",
    val authenticationKind: AuthenticationKind = AuthenticationKind.NONE,
    val password: String = "",
    val privateKey: String = "",
    val passphrase: String = "",
    val shellOptions: ShellOptions = ShellOptions(),
    val savedKey: SshKeyRef? = null,
) {
    override fun toString() = "RemoteConnectionConfig($transport, $authenticationKind)"

    val showsSecretInput: Boolean
        get() = authenticationKind == AuthenticationKind.PASSWORD ||
            (authenticationKind == AuthenticationKind.PRIVATE_KEY && savedKey == null && privateKey.isNotBlank())

    fun validate(): UiText? = when {
        host.isBlank() -> uiText(R.string.validation_choose_host)
        port.toIntOrNull() !in 1..65535 -> uiText(R.string.validation_port)
        username.isBlank() -> uiText(R.string.validation_username)
        shellOptions.tmux && !ShellOptions.validPath(shellOptions.tmuxPath) ||
            shellOptions.herdr && !ShellOptions.validPath(shellOptions.herdrPath) ->
            uiText(R.string.shell_path_invalid)
        authenticationKind == AuthenticationKind.PASSWORD && password.isEmpty() ->
            uiText(R.string.validation_password)
        authenticationKind == AuthenticationKind.PRIVATE_KEY && (
            if (savedKey == null) privateKey.isBlank()
            else privateKey.isNotEmpty() || passphrase.isNotEmpty() || password.isNotEmpty()
        ) -> uiText(R.string.ssh_key_choose)
        else -> null
    }

    fun request(
        expectedHostKey: String?,
        compression: Boolean = true,
    ) =
        NativeSessionRequest(
            host = host.trim(),
            username = username.trim(),
            authentication = when (authenticationKind) {
                AuthenticationKind.NONE -> SshAuthentication.None
                AuthenticationKind.PASSWORD -> SshAuthentication.Password(password)
                AuthenticationKind.PRIVATE_KEY -> savedKey?.let {
                    SshAuthentication.ManagedKey(it.fingerprint)
                } ?: SshAuthentication.PrivateKey(
                    privateKey = privateKey,
                    passphrase = passphrase.ifEmpty { null },
                )
            },
            expectedHostKey = expectedHostKey,
            compression = compression,
        )

    val portNumber: Int
        get() = port.toInt()

    val endpoint: String
        get() = "${host.trim()}:$portNumber"
}

/** Fingerprints are not secrets and are kept separately from encrypted credentials. */
internal class KnownHostStore(context: Context) {
    private val appContext = context.applicationContext
    private fun preferences(config: RemoteConnectionConfig) = appContext.getSharedPreferences(
        scopedPreferenceName("known_ssh_hosts", if (config.transport == SshTransport.TAILNET) config.tailnetProfileId else null), Context.MODE_PRIVATE)

    fun fingerprint(config: RemoteConnectionConfig): String? =
        preferences(config).getString(config.endpoint, null)

    fun trust(config: RemoteConnectionConfig, fingerprint: String) {
        require(fingerprint.startsWith("SHA256:"))
        preferences(config).edit().putString(config.endpoint, fingerprint).apply()
    }

    fun forget(config: RemoteConnectionConfig) {
        preferences(config).edit().remove(config.endpoint).apply()
    }
}

/** Per-host SSH settings encrypted with a non-exportable Android Keystore key. */
internal class SshProfileStore(context: Context, private val profileId: String? = null) {
    private val app = context.applicationContext
    private val scope = scopedPreferenceName(PREFERENCES_NAME, profileId)
    private val preferences = context.getSharedPreferences(scope, Context.MODE_PRIVATE)

    fun contains(hostId: String): Boolean = preferences.contains(preferenceKey(hostId))

    fun load(hostId: String): RemoteConnectionConfig? {
        val key = preferenceKey(hostId)
        val encoded = preferences.getString(key, null) ?: return null
        return decode(key, encoded)?.let { config ->
            if (profileId != null && config.transport == SshTransport.TAILNET) config.copy(tailnetProfileId = profileId) else config
        }
    }

    private fun decode(key: String, encoded: String): RemoteConnectionConfig? = runCatching {
            val parts = encoded.split(':', limit = 3)
            require(parts.size == 3 && parts[0] in setOf(LEGACY, PROFILE, LINK))
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(
                Cipher.DECRYPT_MODE,
                encryptionKey(create = false),
                GCMParameterSpec(GCM_TAG_BITS, Base64.decode(parts[1], Base64.NO_WRAP)),
            )
            if (parts[0] != LEGACY) cipher.updateAAD("${parts[0]}|$scope|$key".toByteArray())
            val bytes = cipher.doFinal(Base64.decode(parts[2], Base64.NO_WRAP))
            val document = try { JSONObject(String(bytes, StandardCharsets.UTF_8)) } finally { bytes.fill(0) }
            val kind = AuthenticationKind.valueOf(document.getString("authenticationKind"))
            val ref = if (parts[0] == LINK) {
                require(kind == AuthenticationKind.PRIVATE_KEY)
                require(!document.has("password") && !document.has("privateKey") && !document.has("passphrase"))
                val id = document.getString("savedKeyId")
                val fingerprint = document.getString("savedKeyFingerprint")
                require(java.util.UUID.fromString(id).toString() == id && fingerprint.startsWith("SHA256:"))
                SshKeyRef(id, fingerprint)
            } else {
                require(!document.has("savedKeyId") && !document.has("savedKeyFingerprint"))
                null
            }
            RemoteConnectionConfig(
                host = document.optString("host"),
                transport = SshTransport.valueOf(document.optString("transport", SshTransport.TAILNET.name)),
                tailnetProfileId = document.optString("tailnetProfileId").takeIf { it.isNotBlank() },
                port = document.optString("port", "22"),
                username = document.optString("username"),
                authenticationKind = kind,
                password = document.optString("password"),
                privateKey = document.optString("privateKey"),
                passphrase = document.optString("passphrase"),
                shellOptions = ShellOptions.fromSettings(document.optJSONObject("shellOptions")),
                savedKey = ref,
            )
        }.getOrNull()

    fun save(hostId: String, config: RemoteConnectionConfig) = saveDurably(hostId, config)

    fun saveDurably(hostId: String, config: RemoteConnectionConfig) =
        synchronized(SshKeyRepository.commitLock) {
            writeEncryptedDurably(hostId, encrypt(hostId, config))
        }

    /** Encrypted journal value; never store the plaintext configuration in Room. */
    fun encrypt(hostId: String, config: RemoteConnectionConfig): String {
        if (config.authenticationKind == AuthenticationKind.PRIVATE_KEY && config.savedKey != null) {
            require(config.validate() == null)
            SshKeyRepository.get(app).requireAvailable(config.savedKey)
        }
        return encode(preferenceKey(hostId), config)
    }

    private fun encode(key: String, config: RemoteConnectionConfig): String {
        val ref = config.savedKey?.takeIf { config.authenticationKind == AuthenticationKind.PRIVATE_KEY }
        val format = if (ref == null) PROFILE else LINK
        val document = JSONObject()
            .put("host", config.host.trim())
            .put("transport", config.transport.name)
            .put("tailnetProfileId", config.tailnetProfileId)
            .put("port", config.port)
            .put("username", config.username.trim())
            .put("authenticationKind", config.authenticationKind.name)
            .put("shellOptions", config.shellOptions.toSettingsJson())
        when (config.authenticationKind) {
            AuthenticationKind.NONE -> Unit
            AuthenticationKind.PASSWORD -> document.put("password", config.password)
            AuthenticationKind.PRIVATE_KEY -> if (ref != null) {
                document.put("savedKeyId", ref.id).put("savedKeyFingerprint", ref.fingerprint)
            } else {
                document.put("privateKey", config.privateKey).put("passphrase", config.passphrase)
            }
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, encryptionKey(create = true))
        cipher.updateAAD("$format|$scope|$key".toByteArray())
        val bytes = document.toString().toByteArray(StandardCharsets.UTF_8)
        val ciphertext = try { cipher.doFinal(bytes) } finally { bytes.fill(0) }
        return listOf(
            format,
            Base64.encodeToString(cipher.iv, Base64.NO_WRAP),
            Base64.encodeToString(ciphertext, Base64.NO_WRAP),
        ).joinToString(":")
    }

    /** The authenticated envelope type lets us skip password and inline-key records entirely. */
    fun keyUsage(id: String, profileName: String?, hostNames: Map<String, String>): SshKeyUsage {
        val names = hostNames.mapKeys { preferenceKey(it.key) }
        val links = mutableMapOf<String, String>()
        var incomplete = false
        for ((key, encoded) in preferences.all) {
            if (!key.startsWith("host_")) continue
            when ((encoded as? String)?.substringBefore(':')) {
                LEGACY, PROFILE -> continue
                LINK -> {
                    val config = decode(key, encoded)
                    if (config == null) incomplete = true
                    else if (config.savedKey?.id == id) {
                        links["$scope/$key"] = listOfNotNull(profileName ?: names[key], config.endpoint)
                            .joinToString(" · ")
                    }
                }
                else -> incomplete = true
            }
        }
        return SshKeyUsage(links, incomplete)
    }

    fun writeEncryptedDurably(hostId: String, encoded: String) {
        check(preferences.edit().putString(preferenceKey(hostId), encoded).commit()) { "SSH profile write failed" }
    }

    fun removeDurably(hostId: String) {
        check(preferences.edit().remove(preferenceKey(hostId)).commit()) { "SSH profile deletion failed" }
    }

    fun remove(hostId: String) {
        preferences.edit().remove(preferenceKey(hostId)).apply()
    }

    fun migrateLegacyTailnet(context: Context, legacyId: String, traditionalIds: Set<String>) {
        check(profileId == null)
        val protectedKeys = traditionalIds.map(::preferenceKey).toSet()
        val target = context.getSharedPreferences(scopedPreferenceName(PREFERENCES_NAME, legacyId), Context.MODE_PRIVATE)
        val destination = target.edit()
        val source = preferences.edit()
        for ((key, value) in preferences.all) {
            if (value !is String || !key.startsWith("host_")) continue
            if (key in protectedKeys) {
                val config = decode(key, value) ?: continue
                if (config.transport == SshTransport.TAILNET && config.tailnetProfileId == null) {
                    source.putString(key, encode(key, config.copy(tailnetProfileId = legacyId)))
                }
            } else {
                // Legacy ciphertext moves unchanged. Rebind any newer record to its new scope.
                val moved = if (value.startsWith("$LEGACY:")) value else decode(key, value)?.let {
                    SshProfileStore(context, legacyId).encode(key, it.copy(tailnetProfileId = legacyId))
                } ?: value
                destination.putString(key, moved)
                source.remove(key)
            }
        }
        check(destination.commit())
        check(source.commit())
        val oldTrust = context.getSharedPreferences("known_ssh_hosts", Context.MODE_PRIVATE)
        val scopedTrust = context.getSharedPreferences(scopedPreferenceName("known_ssh_hosts", legacyId), Context.MODE_PRIVATE).edit()
        val remainingTrust = oldTrust.edit()
        val traditionalEndpoints = traditionalIds.mapNotNull { load(it)?.endpoint }.toSet()
        for ((endpoint, fingerprint) in oldTrust.all) if (fingerprint is String) {
            scopedTrust.putString(endpoint, fingerprint)
            if (endpoint !in traditionalEndpoints) remainingTrust.remove(endpoint)
        }
        check(scopedTrust.commit())
        check(remainingTrust.commit())
    }

    private fun encryptionKey(create: Boolean): SecretKey = synchronized(profileKeyLock) {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return@synchronized it }
        check(create && !keyStore.containsAlias(KEY_ALIAS))
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setKeySize(256)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build(),
        )
        generator.generateKey()
    }

    private fun preferenceKey(hostId: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(hostId.toByteArray(StandardCharsets.UTF_8))
        return "host_" + digest.joinToString("") { "%02x".format(it) }
    }

    private companion object {
        const val PREFERENCES_NAME = "encrypted_ssh_profiles"
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val KEY_ALIAS = "novascale_ssh_profiles_v1"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val GCM_TAG_BITS = 128
        val profileKeyLock = Any()
        const val LEGACY = "v1"
        const val PROFILE = "v2"
        const val LINK = "v2k"
    }
}

internal data class HostKeyPrompt(
    val fingerprint: String,
    val algorithm: String?,
    val expectedFingerprint: String?,
) {
    val changed: Boolean
        get() = expectedFingerprint != null
}

/** IDs are local opaque identifiers, never paths or control-server URLs. */
internal fun scopedPreferenceName(base: String, profileId: String?): String =
    if (profileId == null) base else {
        require(profileId.matches(Regex("[A-Za-z0-9_-]{1,80}")))
        "${base}_$profileId"
    }
