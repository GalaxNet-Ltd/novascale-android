// Copyright (C) 2026 NovaScale contributors. SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import android.app.Instrumentation
import androidx.room.Room
import cc.galaxnet.novascale.files.SftpFavorite
import cc.galaxnet.novascale.files.SftpFavorites
import cc.galaxnet.novascale.files.SftpFavoritesDatabase
import java.security.KeyStore
import java.util.UUID
import kotlinx.coroutines.runBlocking

/** Real Room and Android Keystore, independent of the application database. */
internal object SftpFavoriteChecks {
    fun run(test: Instrumentation) = runBlocking {
        val name = "sftp-fixture-${UUID.randomUUID()}.db"
        val alias = "novascale.sftp.test.${UUID.randomUUID()}"
        fun open() = Room.databaseBuilder(test.targetContext, SftpFavoritesDatabase::class.java, name).build()
        var db = open()
        try {
            var store = SftpFavorites(test.targetContext, db, alias)
            val work = SftpFavorite("", "node", "/secret-folder", "work", "fixture.invalid:2222",
                "fixture-user", "SHA256:fixture-fingerprint")
            val personal = work.copy(profileId = "personal")
            val routed = work.copy(hostId = "traditional:fixture")
            val direct = routed.copy(profileId = null)
            val fixtures = setOf(work, personal, routed, direct)
            fixtures.forEach { store.add(it) }
            store.add(work)
            val saved = store.load()
            check(saved.size == fixtures.size && saved.map { it.copy(id = "") }.toSet() == fixtures)
            for (row in db.folders().all()) {
                val bytes = row.payload.toString(Charsets.ISO_8859_1)
                check(listOf(work.path, work.endpoint, work.username, work.fingerprint).none { it in bytes })
            }
            db.close()
            db = open()
            store = SftpFavorites(test.targetContext, db, alias)
            check(store.load() == saved)
            store.removeProfile("work")
            check(store.load() == saved.filter { it.profileId != "work" })
            check(runCatching { store.add(routed) }.isFailure)
            store.remove(saved.single { it.profileId == "personal" })
            check(store.load().single().copy(id = "") == direct)
            store.removeHost(direct.hostId)
            check(store.load().isEmpty() && runCatching { store.add(direct) }.isFailure)

            // A row transplanted to a different profile must fail authentication.
            store.add(personal)
            val row = db.folders().all().single()
            db.folders().remove(row.id)
            db.folders().insert(SftpFavoritesDatabase.Folder(row.id, "other", row.host, row.payload))
            check(runCatching { store.load() }.isFailure)
        } finally {
            db.close()
            test.targetContext.deleteDatabase(name)
            KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(alias) }
        }
    }
}
