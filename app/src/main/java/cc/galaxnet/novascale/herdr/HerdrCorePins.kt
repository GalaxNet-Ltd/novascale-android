/*
 * NovaScale for Android
 * Copyright (C) 2026 NovaScale contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package cc.galaxnet.novascale.herdr

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn

// Only opaque display preferences are persisted. Never persist remote names, paths or status text.
private val Context.coreDisplaySettings by preferencesDataStore("herdr_core_display")
private val pinned = stringSetPreferencesKey("pinned")

internal fun corePinKey(scope: String, target: HerdrCoreTarget): String {
    val fields = listOf(scope, target.coreId, target.machineCoreId.orEmpty(), target.terminalId)
    val bytes = fields.joinToString("") { "${it.length}:$it" }.toByteArray()
    return java.util.Base64.getUrlEncoder().withoutPadding()
        .encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes))
}

internal class HerdrCorePins(private val app: Context) {
    // One owner for every picker. A picker can be disposed between edit() and
    // collection, so publish the exact committed set even with no subscribers.
    private val writes = Mutex()
    private val committed = MutableStateFlow<Set<String>?>(null)

    private suspend fun load() = writes.withLock {
        if (committed.value == null) {
            committed.value = app.coreDisplaySettings.data.first()[pinned].orEmpty().toSet()
        }
    }

    fun observe(inventory: Flow<Pair<String, HerdrCoreInventory?>>): Flow<Set<String>> =
        combine(inventory.distinctUntilChanged(), committed.filterNotNull().onStart { load() }) { (scope, current), keys ->
            if (current == null || keys.isEmpty() || scope.isEmpty()) emptySet()
            else current.terminals.mapNotNullTo(mutableSetOf()) { terminal ->
                val target = current.target(terminal.id) ?: return@mapNotNullTo null
                terminal.id.takeIf { corePinKey(scope, target) in keys }
            }
        }.distinctUntilChanged().catch { emit(emptySet()) }.flowOn(Dispatchers.Default)

    suspend fun set(scope: String, target: HerdrCoreTarget, enabled: Boolean) = writes.withLock {
        val key = corePinKey(scope, target)
        val saved = app.coreDisplaySettings.edit { prefs ->
            val keys = prefs[pinned].orEmpty()
            prefs[pinned] = if (enabled) keys + key else keys - key
        }
        committed.value = saved[pinned].orEmpty().toSet()
    }
}
