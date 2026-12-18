// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.review

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Only explicit returns from completed work call this. There is no prompt to replay on startup. */
internal class RateManager(
    private val store: DataStore<Preferences>,
    private val version: String,
    private val today: () -> Long = { LocalDate.now().toEpochDay() },
) {
    private companion object {
        val firstDay = longPreferencesKey("first_use_day")
        val requestDay = longPreferencesKey("request_day")
        val attemptDay = longPreferencesKey("attempt_day")
        val attemptVersion = stringPreferencesKey("attempt_version")
        const val COOLDOWN_DAYS = 90
    }

    suspend fun completedWork(
        canPresent: () -> Boolean,
        prepare: suspend () -> () -> Unit,
    ) {
        try {
            val day = today()
            val history = store.edit { if (it[firstDay] == null) it[firstDay] = day }
            if (!history.eligible(day)) return
            delay(1_200)
            if (!canPresent()) return

            // Serialize competing returns and limit even failed Play lookups to once a day.
            var claimedDay: Long? = null
            store.edit {
                val requestDate = today()
                if (it.eligible(requestDate)) {
                    it[requestDay] = requestDate
                    claimedDay = requestDate
                }
            }
            if (claimedDay != today() || !canPresent()) return
            val launch = withTimeoutOrNull(5_000) { prepare() } ?: return
            if (!canPresent()) return
            launch()
            recordAttempt()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Local storage and Play are both optional. Never interrupt navigation or open a fallback.
        }
    }

    private fun Preferences.eligible(day: Long): Boolean {
        val first = this[firstDay] ?: return false
        if (day <= first || this[attemptVersion] == version) return false
        val requested = this[requestDay]
        if (requested != null && day <= requested) return false
        val attempted = this[attemptDay] ?: return true
        return day - attempted >= COOLDOWN_DAYS
    }

    /** Applies equally to an explicit listing visit. Play never tells us whether a review was left. */
    suspend fun recordAttempt() {
        try {
            // Launching Play can immediately pause or dispose the originating screen.
            withContext(NonCancellable) {
                store.edit {
                    it[attemptDay] = today()
                    it[attemptVersion] = version
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A storage failure must not turn a successful handoff into an error.
        }
    }
}
