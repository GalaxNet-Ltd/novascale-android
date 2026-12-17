// Copyright (C) 2026 NovaScale contributors. SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.remote

import android.content.Context
import androidx.room.Room
import cc.galaxnet.novascale.NovaScaleApplication
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Include the storage identity when comparing confirmations, even for two identically named hosts. */
internal data class SshKeyUsage(internal val links: Map<String, String>, val incomplete: Boolean) {
    val hosts: List<String> get() = links.values.sortedWith(String.CASE_INSENSITIVE_ORDER)
}

/** Application-owned. Room journals every operation that crosses the Keystore boundary. */
internal class SshKeyRepository(private val app: NovaScaleApplication, scope: CoroutineScope) {
    internal val database = Room.databaseBuilder(app, SshKeyDatabase::class.java, "ssh-keys.db").build()
    private val dao get() = database.keys()
    private val protection = SshKeyProtection()
    private val unreadable = mutableSetOf<String>()
    private val mutableKeys = MutableStateFlow<List<SshKeyInfo>>(emptyList())
    private val mutableError = MutableStateFlow(false)
    val keys = mutableKeys.asStateFlow()
    val storageError = mutableError.asStateFlow()

    private class PendingUse(val id: String, val cancel: () -> Unit)
    private val pending = CopyOnWriteArrayList<PendingUse>()

    init {
        scope.launch(Dispatchers.IO) { recover() }
    }

    internal fun recover() = synchronized(commitLock) {
        var failed = false
        try {
            val rows = dao.all()
            for (row in rows) {
                if (row.state == "creating" || row.state == "deleting") {
                    try { cleanup(row.id) } catch (_: Exception) { failed = true }
                }
            }
            mutableKeys.value = rows.filter { it.state == "ready" }.map { it.info() }
        } catch (_: Exception) {
            failed = true
        }
        mutableError.value = failed
    }

    private fun cleanup(id: String) {
        protection.remove(id)
        dao.finishCleanup(id)
        unreadable.remove(id)
    }

    private fun SshKeyEntity.info(): SshKeyInfo {
        val valid = validPublicKey(algorithm, publicKey, fingerprint)
        val usable = valid && id !in unreadable && iv?.size == 12 && ciphertext != null &&
            runCatching { protection.present(id) }.getOrDefault(false)
        return SshKeyInfo(id, label, algorithm, fingerprint, if (valid) publicKey else "", createdAt, usable)
    }

    suspend fun generate(label: String, algorithm: String): SshKeyInfo = withContext(Dispatchers.IO) {
        require(algorithm in setOf("ecdsa-sha2-nistp384", "ecdsa-sha2-nistp521", "ssh-ed25519"))
        prepareSshKey(algorithm, byteArrayOf(), byteArrayOf()) { null }.use { preview ->
            insert(label, preview)
        }
    }

    /** The caller owns and wipes the input. Wipe a result lost during dispatch back to the UI. */
    suspend fun inspect(input: ByteArray, passphrase: ByteArray = byteArrayOf()): SshKeyPreview {
        var result: SshKeyPreview? = null
        try {
            return withContext(Dispatchers.IO) {
                prepareSshKey("", input, passphrase) { publicKey ->
                    synchronized(commitLock) { dao.duplicate(publicKey)?.info() }
                }.also { result = it }
            }
        } catch (failure: Throwable) {
            result?.close()
            throw failure
        }
    }

    suspend fun save(label: String, preview: SshKeyPreview): SshKeyInfo = withContext(Dispatchers.IO) {
        insert(label, preview)
    }

    private fun CoroutineScope.insert(label: String, preview: SshKeyPreview): SshKeyInfo = synchronized(commitLock) {
        ensureActive()
        val title = checkedLabel(label)
        val duplicate = dao.duplicate(preview.publicKey)?.info()
        if (duplicate != null) {
            if (!duplicate.available || (preview.existing != null && preview.existing.id != duplicate.id)) {
                throw SshKeyUnavailableException()
            }
            return@synchronized duplicate
        }
        // A duplicate deleted while confirmation was open must never be relinked.
        if (preview.existing != null) throw SshKeyUnavailableException()
        val id = UUID.randomUUID().toString()
        val row = SshKeyEntity(id, title, preview.algorithm, preview.publicKey, preview.fingerprint,
            System.currentTimeMillis(), "creating", null, null)
        dao.beginCreate(row)
        try {
            val (iv, ciphertext) = preview.withMaterial { protection.seal(row, it) }
            ensureActive()
            check(dao.finishCreate(id, iv, ciphertext) == 1)
        } finally {
            recover()
        }
        checkNotNull(mutableKeys.value.firstOrNull { it.id == id && it.available })
    }

    private fun checkedLabel(label: String) = label.trim().also {
        require(it.length in 1..128 && it.none(Char::isISOControl))
    }

    suspend fun rename(id: String, label: String) = withContext(Dispatchers.IO) {
        synchronized(commitLock) {
            ensureActive()
            check(dao.rename(id, checkedLabel(label)) == 1)
            recover()
        }
    }

    /** Always take the hosts mutex before the key lock. Replay pending credential writes first. */
    suspend fun usage(id: String): SshKeyUsage = withContext(Dispatchers.IO) {
        app.traditionalHosts.withRecoveredHostNames { hosts ->
            synchronized(commitLock) { linkedHosts(id, hosts) }
        }
    }

    private fun linkedHosts(id: String, hosts: Map<String, String>): SshKeyUsage {
        val global = SshProfileStore(app).keyUsage(id, null, hosts)
        val profiles = app.tailnetProfiles.state.value.snapshot?.profiles
        val links = global.links.toMutableMap()
        var incomplete = global.incomplete || profiles == null
        for (profile in profiles.orEmpty()) {
            val usage = SshProfileStore(app, profile.id).keyUsage(id, profile.name, emptyMap())
            links.putAll(usage.links)
            incomplete = incomplete || usage.incomplete
        }
        return SshKeyUsage(links, incomplete)
    }

    suspend fun delete(id: String, confirmed: SshKeyUsage) = withContext(Dispatchers.IO) {
        app.traditionalHosts.withRecoveredHostNames { hosts ->
            synchronized(commitLock) {
                check(confirmed == linkedHosts(id, hosts)) { "SSH key usage changed" }
                ensureActive()
                check(dao.beginDelete(id) == 1)
                mutableKeys.value = mutableKeys.value.filterNot { it.id == id }
                for (use in pending) {
                    if (use.id == id && pending.remove(use)) runCatching { use.cancel() }
                }
                recover()
                check(!protection.present(id))
            }
        }
    }

    /** Called before a dial or a host save. The post-dial decrypt repeats this check. */
    fun requireAvailable(ref: SshKeyRef?) {
        if (ref != null) synchronized(commitLock) { resolve(ref) }
    }

    private fun resolve(ref: SshKeyRef): SshKeyEntity {
        val row = try { dao.find(ref.id) } catch (_: Exception) {
            mutableError.value = true
            throw SshKeyUnavailableException()
        }
        if (row == null || row.fingerprint != ref.fingerprint) throw SshKeyUnavailableException()
        if (!row.info().available) unavailable(ref.id)
        return row
    }

    private fun unavailable(id: String): Nothing {
        unreadable.add(id)
        mutableKeys.value = mutableKeys.value.map { if (it.id == id) it.copy(available = false) else it }
        throw SshKeyUnavailableException()
    }

    /** IO only. Only the brief native handoff runs inside the block, never network IO. */
    fun <T> withKey(ref: SshKeyRef, block: (ByteArray) -> T): T = synchronized(commitLock) {
        val row = resolve(ref)
        val material = try { protection.decrypt(row) } catch (_: Exception) { unavailable(ref.id) }
        try { block(material) } finally { material.fill(0) }
    }

    /** Install inside withKey. Removal on authentication or close never blocks the main thread. */
    fun onDeletion(ref: SshKeyRef, cancel: () -> Unit): AutoCloseable {
        check(Thread.holdsLock(commitLock))
        val use = PendingUse(ref.id, cancel)
        pending.add(use)
        return AutoCloseable { pending.remove(use) }
    }

    companion object {
        internal val commitLock = Any()
        fun get(context: Context) = (context.applicationContext as NovaScaleApplication).sshKeys
    }
}
