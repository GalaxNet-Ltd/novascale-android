// Copyright (C) 2026 NovaScale contributors. SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.files

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.widget.Toast
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.room.Room
import cc.galaxnet.novascale.NovaScaleApplication
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.core.TailnetBackend
import cc.galaxnet.novascale.core.TailnetState
import cc.galaxnet.novascale.remote.RemoteConnectionConfig
import cc.galaxnet.novascale.remote.SshProfileStore
import cc.galaxnet.novascale.remote.SshTransport
import cc.galaxnet.novascale.sshHost
import cc.galaxnet.novascale.terminalfeature.upload.validUploadFileName
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal data class SftpFavorite(
    val id: String, val hostId: String, val path: String, val profileId: String?,
    val endpoint: String, val username: String, val fingerprint: String,
    val resolvedPath: String = path,
) {
    val traditional get() = hostId.startsWith("traditional:")

    fun matches(hostId: String, config: RemoteConnectionConfig): Boolean {
        if (this.hostId != hostId || hostId.isBlank() || config.username.trim() != username ||
            config.port.toIntOrNull() == null || config.endpoint != endpoint) return false
        return when (config.transport) {
            SshTransport.TAILNET -> !profileId.isNullOrBlank() && config.tailnetProfileId == profileId
            SshTransport.DIRECT -> traditional && profileId == null
        }
    }

    override fun toString() = "SftpFavorite($id)"
}

/** A folder can be selected only at the server-confirmed absolute path. Never normalize a link away. */
internal fun validShareDirectory(path: String): Boolean = path == "/" ||
    (path.startsWith('/') && path.toByteArray().size <= 4095 &&
        path.drop(1).split('/').all {
            it.trim() == it && validUploadFileName(it)
        })

/** Keep account names, fingerprints, endpoints and folder names out of plaintext Room storage. */
internal class SftpFavorites(
    context: Context,
    internal val database: SftpFavoritesDatabase = Room.databaseBuilder(
        context.applicationContext, SftpFavoritesDatabase::class.java, "sftp-favorites.db").build(),
    private val alias: String = "novascale.sftp.favorites.v1",
) {
    private val dao get() = database.folders()
    internal val revision = MutableStateFlow(0L)
    private val removedHosts = mutableSetOf<String>()
    private val removedProfiles = mutableSetOf<String>()
    private val secret by lazy {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        store.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    private fun aad(id: String, profile: String, host: String) =
        "$id:${profile.length}:$profile:$host".toByteArray()

    private fun read(): List<SftpFavorite> = dao.all().map { row ->
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(128, row.payload.copyOfRange(0, 12)))
        cipher.updateAAD(aad(row.id, row.profile, row.host))
        val json = JSONObject(String(cipher.doFinal(row.payload, 12, row.payload.size - 12), Charsets.UTF_8))
        SftpFavorite(row.id, row.host, json.getString("path"), row.profile.ifEmpty { null },
            json.getString("endpoint"), json.getString("user"), json.getString("fingerprint"),
            json.optString("resolvedPath", json.getString("path")))
    }

    suspend fun load() = withContext(Dispatchers.IO) { synchronized(this@SftpFavorites) { read() } }

    suspend fun add(folder: SftpFavorite) = mutate {
        require(folder.hostId.isNotBlank() && folder.hostId !in removedHosts && folder.profileId !in removedProfiles)
        require(validShareDirectory(folder.path) && validShareDirectory(folder.resolvedPath) &&
            folder.fingerprint.startsWith("SHA256:"))
        if (read().any { it.copy(id = folder.id) == folder }) return@mutate
        val id = UUID.randomUUID().toString()
        val profile = folder.profileId.orEmpty()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secret)
        cipher.updateAAD(aad(id, profile, folder.hostId))
        val payload = JSONObject().put("path", folder.path).put("resolvedPath", folder.resolvedPath)
            .put("endpoint", folder.endpoint)
            .put("user", folder.username).put("fingerprint", folder.fingerprint).toString().toByteArray()
        dao.insert(SftpFavoritesDatabase.Folder(id, profile, folder.hostId, cipher.iv + cipher.doFinal(payload)))
    }

    suspend fun remove(favorite: SftpFavorite) = mutate { dao.remove(favorite.id) }

    suspend fun removeProfile(id: String) = mutate {
        require(id.isNotBlank())
        dao.removeProfile(id)
        removedProfiles.add(id)
    }

    /** Called from the traditional host deletion journal on its IO worker. */
    @Synchronized
    fun removeHost(id: String) {
        dao.removeHost(id)
        removedHosts.add(id)
        revision.value++
    }

    private suspend fun mutate(block: () -> Unit) = withContext(Dispatchers.IO) {
        synchronized(this@SftpFavorites) {
            block()
            revision.value++
        }
        Unit
    }
}

@Composable
internal fun rememberSftpFavorites(): List<SftpFavorite> {
    val context = LocalContext.current
    val store = (context.applicationContext as NovaScaleApplication).sftpFavorites
    val revision by store.revision.collectAsStateWithLifecycle()
    var folders by remember(store) { mutableStateOf(emptyList<SftpFavorite>()) }
    LaunchedEffect(store, revision) {
        try {
            folders = store.load()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            folders = emptyList()
            Toast.makeText(context, R.string.sftp_favorite_failed, Toast.LENGTH_SHORT).show()
        }
    }
    return folders
}

/** Path and account frozen at review time. No credentials are retained by a favorite. */
internal fun SftpConnectionState.reviewedFolder(hostId: String, config: RemoteConnectionConfig): SftpFavorite? {
    val resolved = canonicalPath ?: return null
    if (!connected || busy || !validShareDirectory(currentPath) || !validShareDirectory(resolved)) return null
    val key = security?.hostFingerprint?.takeIf { it.startsWith("SHA256:") } ?: return null
    val profile = config.tailnetProfileId.takeIf { config.transport == SshTransport.TAILNET }
    return SftpFavorite("", hostId, currentPath, profile, config.endpoint, config.username.trim(), key, resolved)
        .takeIf { it.matches(hostId, config) }
}

internal fun SftpFavorite.routeActive(context: Context, tailnet: TailnetBackend): Boolean {
    if (profileId == null) return traditional
    val profiles = (context.applicationContext as NovaScaleApplication).tailnetProfiles.state.value
    return !profiles.busy && profiles.active?.id == profileId && tailnet.currentProfileId == profileId &&
        tailnet.currentState is TailnetState.Running
}

/** Re-read the saved host after potentially slow provider I/O. */
internal suspend fun SftpFavorite.stillSaved(context: Context, tailnet: TailnetBackend): Boolean {
    val current = if (traditional) {
        val hosts = (context.applicationContext as NovaScaleApplication).traditionalHosts
        val host = hosts.hosts.value.firstOrNull { it.id == hostId } ?: return false
        hosts.load(host) ?: return false
    } else {
        val stored = SshProfileStore(context, profileId).load(hostId) ?: return false
        val peer = tailnet.currentPeers.firstOrNull { it.stableNodeId == hostId } ?: return false
        stored.copy(host = stored.host.ifBlank { peer.sshHost() })
    }
    return matches(hostId, current)
}
