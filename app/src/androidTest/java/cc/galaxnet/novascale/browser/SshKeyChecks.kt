// Copyright (C) 2026 NovaScale contributors. SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import android.app.Instrumentation
import android.content.Context
import android.util.Base64
import cc.galaxnet.novascale.NovaScaleApplication
import cc.galaxnet.novascale.remote.*
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/** Disposable records only. Never exports a fixture key or reads another host's private bytes. */
internal object SshKeyChecks {
    fun run(test: Instrumentation) = runBlocking(Dispatchers.IO) {
        val app = test.targetContext.applicationContext as NovaScaleApplication
        val keys = SshKeyRepository.get(app)
        val prefix = "Fixture ${UUID.randomUUID()}"
        val created = mutableSetOf<String>()
        suspend fun generate(algorithm: String) = keys.generate(prefix, algorithm).also { created += it.id }
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        try {
            check(runCatching { keys.inspect(byteArrayOf(1, 2)) }.exceptionOrNull() is SshKeyImportException)
            check(runCatching { keys.inspect(ByteArray(SSH_KEY_LIMIT + 1)) }.exceptionOrNull() is SshKeyImportException)
            val key = generate("ecdsa-sha2-nistp384")
            val row = checkNotNull(keys.database.keys().find(key.id))
            checkPrivateStorage(app)
            val alias = SshKeyProtection.alias(key.id)
            check(store.getKey(alias, null).encoded == null)
            check(row.iv.size == 12 && row.ciphertext.isNotEmpty())
            check(key.available && key.algorithm == "ecdsa-sha2-nistp384")
            keys.rename(key.id, "$prefix renamed")
            keys.recover()
            check(keys.keys.value.single { it.id == key.id }.label == "$prefix renamed")
            var borrowed: ByteArray? = null
            val material = keys.withKey(key.ref) { borrowed = it; it.copyOf() }
            check(checkNotNull(borrowed).all { it == 0.toByte() })
            check(runCatching {
                keys.withKey(key.ref) { borrowed = it; error("deliberate startup failure") }
            }.isFailure)
            check(checkNotNull(borrowed).all { it == 0.toByte() })
            check(row.ciphertext.size == material.size + 16)
            try {
                keys.inspect(material).use { preview ->
                    check(preview.existing?.id == key.id)
                    check(keys.save("duplicate", preview).label == "$prefix renamed")
                }
                check(runCatching { keys.inspect(key.publicKey.toByteArray()) }.exceptionOrNull() is SshKeyImportException)
                check(runCatching { keys.requireAvailable(key.ref.copy(fingerprint = "SHA256:other")) }
                    .exceptionOrNull() is SshKeyUnavailableException)
                links(app, key, material)
                check(!store.containsAlias(alias))
                keys.inspect(material).use { preview ->
                    check(preview.existing == null)
                    val replaced = keys.save(prefix, preview)
                    created += replaced.id
                    check(replaced.id != key.id && replaced.fingerprint == key.fingerprint)
                    check(runCatching { keys.requireAvailable(key.ref) }.exceptionOrNull() is SshKeyUnavailableException)
                    val tampered = checkNotNull(keys.database.keys().find(replaced.id)).ciphertext
                    tampered[0] = (tampered[0].toInt() xor 1).toByte()
                    keys.database.openHelper.writableDatabase.execSQL(
                        "UPDATE ssh_keys SET ciphertext = ? WHERE id = ?", arrayOf(tampered, replaced.id))
                    check(runCatching { keys.withKey(replaced.ref) { error("tampered key was returned") } }
                        .exceptionOrNull() is SshKeyUnavailableException)
                    check(!keys.keys.value.single { it.id == replaced.id }.available)
                }
            } finally {
                material.fill(0)
            }

            val lost = generate("ssh-ed25519")
            val lostAlias = SshKeyProtection.alias(lost.id)
            store.deleteEntry(lostAlias)
            check(runCatching { keys.requireAvailable(lost.ref) }.exceptionOrNull() is SshKeyUnavailableException)
            check(!store.containsAlias(lostAlias))

            val interrupted = generate("ecdsa-sha2-nistp521")
            check(keys.database.keys().beginDelete(interrupted.id) == 1)
            check(runCatching { keys.requireAvailable(interrupted.ref) }.exceptionOrNull() is SshKeyUnavailableException)
            keys.recover()
            check(!store.containsAlias(SshKeyProtection.alias(interrupted.id)))
            check(keys.database.keys().all().none { it.id == interrupted.id })
            prepareSshKey("ssh-ed25519", byteArrayOf(), byteArrayOf()) { null }.use { generated ->
                interruptedCreation(keys, generated)
                generated.withMaterial { input ->
                    prepareSshKey("", input, byteArrayOf()) { null }.use { imported ->
                        check(imported.fingerprint == generated.fingerprint)
                        interruptedCreation(keys, imported)
                    }
                }
            }
        } finally {
            for (id in created) if (keys.database.keys().find(id) != null) keys.delete(id, keys.usage(id))
            keys.recover()
            check(keys.keys.value.none { it.id in created })
        }
    }

    /** Simulate a process death after key wrapping and before the final Room commit. */
    /** Check the on-disk SQLite files as well as the Room projection, including uncheckpointed writes. */
    private fun checkPrivateStorage(app: NovaScaleApplication) {
        val database = app.getDatabasePath("ssh-keys.db")
        check(database.isFile)
        val marker = "BEGIN OPENSSH PRIVATE KEY".toByteArray()
        for (suffix in listOf("", "-wal", "-journal")) {
            val file = java.io.File(database.path + suffix)
            if (!file.isFile) continue
            file.inputStream().buffered().use { stream ->
                var matched = 0
                while (true) {
                    val byte = stream.read()
                    if (byte == -1) break
                    matched = when (byte) {
                        marker[matched].toInt() -> matched + 1
                        marker.first().toInt() -> 1
                        else -> 0
                    }
                    check(matched < marker.size) { "Found unencrypted SSH key material" }
                }
            }
        }
    }

    private fun interruptedCreation(keys: SshKeyRepository, preview: SshKeyPreview) {
        val id = UUID.randomUUID().toString()
        val pending = SshKeyEntity(id, "Pending", preview.algorithm, preview.publicKey, preview.fingerprint,
            1L, "creating", null, null)
        val protection = SshKeyProtection()
        synchronized(SshKeyRepository.commitLock) {
            keys.database.keys().beginCreate(pending)
            try {
                preview.withMaterial { protection.seal(pending, it) }
                check(protection.present(id))
                check(keys.database.keys().find(id) == null)
                check(runCatching { keys.requireAvailable(SshKeyRef(id, preview.fingerprint)) }
                    .exceptionOrNull() is SshKeyUnavailableException)
            } finally {
                keys.recover()
            }
            check(!protection.present(id))
            check(keys.database.keys().all().none { it.id == id })
        }
    }

    private suspend fun links(app: NovaScaleApplication, key: SshKeyInfo, material: ByteArray) {
        val keys = app.sshKeys
        val suffix = UUID.randomUUID().toString()
        val peer = "peer-$suffix"
        val profile = SshProfileStore(app, suffix)
        val host = RemoteConnectionConfig(host = "fixture.invalid", username = "fixture", transport = SshTransport.DIRECT,
            authenticationKind = AuthenticationKind.PRIVATE_KEY, savedKey = key.ref)
        val scoped = host.copy(transport = SshTransport.TAILNET, tailnetProfileId = suffix)
        val before = keys.usage(key.id)
        val direct = app.traditionalHosts.save(null, "Test $suffix",
            host.copy(authenticationKind = AuthenticationKind.NONE, savedKey = null))
        try {
            // A link saved to the journal must count before a stale deletion confirmation.
            val journal = app.traditionalHosts.database.hosts()
            journal.save(TraditionalHostEntity(direct.id, direct.name, SshProfileStore(app).encrypt(direct.id, host), false))
            check(runCatching { keys.delete(key.id, before) }.isFailure)
            check(journal.all().single { it.id == direct.id }.pendingCredential == null)
            check(app.traditionalHosts.load(direct) == host)
            check(host.copy(privateKey = "conflict").validate() != null)
            val auth = JSONObject(host.request(null).toJson()).getJSONObject("authentication")
            check(auth.getString("type") == "managed_key" && auth.getString("fingerprint") == key.fingerprint)
            check(!auth.has("private_key") && !auth.has("passphrase"))
            val usage = keys.usage(key.id)
            check(usage.hosts.any { it.contains(suffix) })
            // Simulate an upgrade with the app's original unbound AES-GCM envelope.
            profile.writeEncryptedDurably(peer, legacy(material))
            val old = checkNotNull(profile.load(peer))
            check(old.savedKey == null && old.privateKey.toByteArray().contentEquals(material))
            profile.saveDurably(peer, scoped)
            check(profile.load(peer) == scoped)
            check(profile.keyUsage(key.id, "Test profile", emptyMap()).hosts.single().contains("fixture.invalid"))
            profile.writeEncryptedDurably("other", profile.encrypt(peer, scoped))
            check(profile.load("other") == null)
            check(profile.keyUsage(key.id, "Test profile", emptyMap()).incomplete)
            profile.writeEncryptedDurably("other", SshProfileStore(app).encrypt("other", host))
            check(profile.load("other") == null)
            val password = scoped.copy(authenticationKind = AuthenticationKind.PASSWORD, password = "test-only")
            profile.saveDurably(peer, password)
            check(profile.load(peer) == password.copy(savedKey = null))

            var pendingCancelled = false
            keys.withKey(key.ref) {
                keys.onDeletion(key.ref) { pendingCancelled = true }
                keys.onDeletion(key.ref) { pendingCancelled = false }.close()
            }
            keys.delete(key.id, usage)
            check(pendingCancelled)
            check(app.traditionalHosts.load(direct)?.savedKey == key.ref)
            check(runCatching { app.traditionalHosts.save(direct, direct.name, host) }
                .exceptionOrNull() is SshKeyUnavailableException)
        } finally {
            app.traditionalHosts.delete(direct)
            app.deleteSharedPreferences(scopedPreferenceName("encrypted_ssh_profiles", suffix))
        }
    }

    private fun legacy(privateKey: ByteArray): String {
        val keystore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keystore.getKey("novascale_ssh_profiles_v1", null))
        val old = JSONObject().put("host", "fixture.invalid").put("username", "fixture")
            .put("authenticationKind", "PRIVATE_KEY").put("privateKey", String(privateKey, Charsets.UTF_8))
            .toString().toByteArray()
        val ciphertext = try { cipher.doFinal(old) } finally { old.fill(0) }
        return listOf("v1", Base64.encodeToString(cipher.iv, Base64.NO_WRAP),
            Base64.encodeToString(ciphertext, Base64.NO_WRAP)).joinToString(":")
    }
}
