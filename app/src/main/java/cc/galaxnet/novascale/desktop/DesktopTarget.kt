// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.desktop

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import cc.galaxnet.novascale.NovaScaleApplication
import cc.galaxnet.novascale.core.TailnetPeer
import cc.galaxnet.novascale.core.TailnetState
import cc.galaxnet.novascale.remote.RemoteConnectionConfig
import cc.galaxnet.novascale.remote.SshTransport
import cc.galaxnet.novascale.remote.TraditionalHost
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val DESKTOP_PORT = 21118

private fun digest(vararg fields: String) = MessageDigest.getInstance("SHA-256")
    .digest(fields.joinToString("") { "${it.length}:$it" }.toByteArray()).joinToString("") { "%02x".format(it) }

/** No passwords or SSH credentials in navigation state. */
internal data class DesktopTarget(
    val label: String,
    val hostId: String,
    val address: String,
    val transport: SshTransport,
    val profile: String?,
    val peerDigest: String?,
    val savedHost: Boolean,
) {
    val scope get() = desktopScope(profile, hostId) + digest(
        transport.name, peerDigest.orEmpty(), if (savedHost) address else "", savedHost.toString())
    fun identity(port: Int) = scope + "." + port
    fun route(port: Int) = RemoteConnectionConfig(host = address, transport = transport,
        port = port.toString(), tailnetProfileId = profile)

    fun matches(peers: List<TailnetPeer>): Boolean {
        if (savedHost || peerDigest.isNullOrBlank() || hostId.isBlank() || address.isBlank()) return false
        val peer = peers.singleOrNull { address in it.addresses } ?: return false
        return peer.stableNodeId == hostId && peer.nodeKeyDigest == peerDigest
    }

    fun matches(saved: RemoteConnectionConfig?): Boolean = savedHost && saved != null &&
        saved.host.trim() == address && saved.transport == transport && saved.tailnetProfileId == profile

    fun live(app: NovaScaleApplication): Boolean {
        val node = app.tailnetBackend
        if (address.isEmpty() || hostId.isBlank()) return false
        if (transport == SshTransport.TAILNET && (profile.isNullOrBlank() ||
            app.tailnetProfiles.state.value.active?.id != profile || node.currentProfileId != profile ||
            node.currentState !is TailnetState.Running)) return false
        if (!savedHost) return matches(node.currentPeers)
        return app.traditionalHosts.hosts.value.any {
            it.id == hostId && it.address.trim() == address && it.transport == transport
        }
    }

    suspend fun verify(app: NovaScaleApplication) {
        if (!live(app)) throw RouteChanged()
        val current = if (savedHost) {
            matches(app.traditionalHosts.load(TraditionalHost(hostId, label)))
        } else matches(app.tailnetBackend.peers())
        if (!current || !live(app)) throw RouteChanged()
    }

    companion object {
        fun discovered(peer: TailnetPeer, profile: String?) = DesktopTarget(
            peer.displayName, peer.stableNodeId,
            peer.addresses.firstOrNull { ':' !in it } ?: peer.addresses.firstOrNull().orEmpty(),
            SshTransport.TAILNET, profile, peer.nodeKeyDigest, false,
        )
        fun saved(host: TraditionalHost, config: RemoteConnectionConfig) = DesktopTarget(
            host.name, host.id, config.host.trim(), config.transport, config.tailnetProfileId, null, true,
        )
    }
}

internal class RouteChanged : Exception()

private fun desktopScope(profile: String?, host: String) =
    digest(profile.orEmpty()) + "." + digest(host) + "."

/** AES-GCM with route-specific AAD. Only hashed indexes and confirmed ports are outside ciphertext. */
// Check the commit result so a failed durable write is never reported as a successful save.
@android.annotation.SuppressLint("UseKtx")
internal class DesktopSecrets(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("desktop_credentials_v1", Context.MODE_PRIVATE)

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true).build())
        return generator.generateKey()
    }

    suspend fun lastPort(target: DesktopTarget) = withContext(Dispatchers.IO) {
        prefs.getInt(target.scope, DESKTOP_PORT).takeIf { it in 1..65535 } ?: DESKTOP_PORT
    }
    suspend fun has(target: DesktopTarget, port: Int) = withContext(Dispatchers.IO) {
        prefs.contains(target.identity(port))
    }
    suspend fun any(target: DesktopTarget) = withContext(Dispatchers.IO) {
        val prefix = desktopScope(target.profile, target.hostId)
        prefs.all.keys.any { it.startsWith(prefix) && it.count { ch -> ch == '.' } == 3 }
    }

    fun generation(): Long = synchronized(lock) { version }

    suspend fun read(target: DesktopTarget, port: Int): String = withContext(Dispatchers.IO) {
        synchronized(lock) {
            val tag = target.identity(port)
            val fields = checkNotNull(prefs.getString(tag, null)).split(':')
            require(fields.size == 2)
            val cipher = Cipher.getInstance(CIPHER)
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(fields[0], Base64.NO_WRAP)))
            cipher.updateAAD(tag.toByteArray())
            cipher.doFinal(Base64.decode(fields[1], Base64.NO_WRAP)).decodeToString()
        }
    }

    suspend fun confirmed(target: DesktopTarget, port: Int, password: String?, expected: Long) = withContext(Dispatchers.IO) {
        synchronized(lock) {
            if (expected != version) throw RouteChanged()
            val edit = prefs.edit().putInt(target.scope, port)
            if (!password.isNullOrEmpty()) {
                val tag = target.identity(port)
                val cipher = Cipher.getInstance(CIPHER)
                cipher.init(Cipher.ENCRYPT_MODE, key())
                cipher.updateAAD(tag.toByteArray())
                val encrypted = cipher.doFinal(password.toByteArray())
                edit.putString(tag, Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
                    Base64.encodeToString(encrypted, Base64.NO_WRAP))
            }
            check(edit.commit())
        }
    }

    suspend fun forget(target: DesktopTarget) = withContext(Dispatchers.IO) {
        clear { it.startsWith(desktopScope(target.profile, target.hostId)) }
    }
    fun deleteHost(id: String) = clear { it.substringAfter('.').startsWith(digest(id) + ".") }
    fun deleteProfile(id: String) = clear { it.startsWith(digest(id) + ".") }
    private fun clear(matches: (String) -> Boolean) = synchronized(lock) {
        version++
        val edit = prefs.edit()
        prefs.all.keys.filter(matches).forEach { edit.remove(it) }
        check(edit.commit())
    }
    private companion object {
        const val ALIAS = "novascale_desktop_v1"
        const val CIPHER = "AES/GCM/NoPadding"
        val lock = Any()
        var version = 0L
    }
}
