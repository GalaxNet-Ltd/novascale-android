// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.review

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import cc.galaxnet.novascale.AppDestination
import cc.galaxnet.novascale.AppSection
import cc.galaxnet.novascale.NovaScaleNavigationModel
import cc.galaxnet.novascale.NovaScaleNavigationState
import cc.galaxnet.novascale.SshEditor
import cc.galaxnet.novascale.core.TailnetPeer
import cc.galaxnet.novascale.desktop.DesktopTarget
import cc.galaxnet.novascale.remote.TraditionalHost
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class RateManagerTest {
    @get:Rule val folder = TemporaryFolder()
    private var day = 20_000L
    private var attempts = 0
    private var requests = 0
    private var idle = true

    private fun TestScope.store() = PreferenceDataStoreFactory.create(scope = backgroundScope) {
        File(folder.root, "review.preferences_pb")
    }

    private suspend fun RateManager.complete() = completedWork({ idle }) {
        requests++
        return@completedWork { attempts++ }
    }

    @Test fun requiresDifferentDaysAndHonorsVersionAndCooldownAcrossRecreation() = runTest {
        val preferences = store()
        fun manager(version: String) = RateManager(preferences, version) { day }
        repeat(3) { manager("1.2").complete() }
        assertEquals(0, requests)
        day++
        manager("1.2").complete()
        assertEquals(1, attempts)
        day += 89
        manager("1.3").complete()
        day++
        manager("1.2").complete()
        assertEquals(1, requests)
        manager("1.3").complete()
        assertEquals(2, attempts)
        day -= 100
        manager("1.4").complete()
        assertEquals(2, requests)
    }

    @Test fun manualListingSuppressesAnAutomaticPrompt() = runTest {
        val preferences = store()
        val manager = RateManager(preferences, "1.2") { day }
        manager.complete()
        manager.recordAttempt()
        day++
        RateManager(preferences, "1.3") { day }.complete()
        day += 90
        manager.complete()
        assertEquals(0, requests)
    }

    @Test fun simultaneousReturnsCanOnlyLaunchOnce() = runTest {
        val preferences = store()
        val manager = RateManager(preferences, "1.2") { day }
        manager.complete()
        day++
        val jobs = List(3) { launch { manager.complete() } }
        jobs.forEach { it.join() }
        assertEquals(1, requests)
        assertEquals(1, attempts)
    }

    @Test fun busyOrStaleReturnDoesNotLaunchOrSpendVersionLimit() = runTest {
        val manager = RateManager(store(), "1.2") { day }
        manager.complete()
        day++
        idle = false
        manager.complete()
        assertEquals(0, requests)
        idle = true
        manager.completedWork({ idle }) {
            delay(200)
            idle = false
            return@completedWork { attempts++ }
        }
        assertEquals(0, attempts)
        idle = true
        day++
        manager.complete()
        assertEquals(1, attempts)
    }

    @Test fun unavailablePlayTimesOutSilentlyAndRetriesOnlyAfterFreshWorkAnotherDay() = runTest {
        val manager = RateManager(store(), "1.2") { day }
        manager.complete()
        day++
        manager.completedWork({ true }) { error("Play unavailable") }
        manager.complete()
        assertEquals(0, attempts)
        day++
        manager.completedWork({ true }) { awaitCancellation() }
        manager.complete()
        assertEquals(0, attempts)
        day++
        manager.complete()
        assertEquals(1, attempts)
    }

    @Test fun pauseCancelsInFlightRequest() = runTest {
        val manager = RateManager(store(), "1.2") { day }
        manager.complete()
        day++
        val started = CompletableDeferred<Unit>()
        val job = launch {
            manager.completedWork({ true }) {
                started.complete(Unit)
                delay(100)
                return@completedWork { attempts++ }
            }
        }
        started.await()
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertEquals(0, attempts)
    }

    @Test fun failedLookupAfterMidnightUsesTheNewDaysAllowance() = runTest {
        val manager = RateManager(store(), "1.2") { day }
        manager.complete()
        day++
        launch { delay(600); day++ }
        manager.completedWork({ true }) {
            requests++
            error("Play unavailable")
        }
        manager.complete()
        assertEquals(1, requests)
        assertEquals(0, attempts)
        day++
        manager.complete()
        assertEquals(1, attempts)
    }

    @Test fun backFromHostToHomeCancelsIdleReturnWithoutUsingLookup() = runTest {
        val manager = RateManager(store(), "1.2") { day }
        manager.complete()
        day++
        val model = NovaScaleNavigationModel()
        model.open(AppDestination.TraditionalHostDetail(TraditionalHost("id", "Test")))
        val pending = checkNotNull(launchReviewOnReturn(model.uiState, manager, { true }) {
            requests++
            return@launchReviewOnReturn { attempts++ }
        })
        delay(600)
        model.open(null)
        pending.join()
        assertTrue(pending.isCancelled)
        assertEquals(0, requests)
        launchReviewOnReturn(model.uiState, manager, { true }) { { attempts++ } }?.join()
        assertEquals(1, attempts)
    }

    @Test fun backDuringPlayLookupCancelsEvenWhenHomeAlsoAllowsReviews() = runTest {
        val manager = RateManager(store(), "1.2") { day }
        manager.complete()
        day++
        val model = NovaScaleNavigationModel()
        val host = AppDestination.Host(TailnetPeer("id", "Test host", null, emptyList(), true, true))
        model.open(host)
        val started = CompletableDeferred<Unit>()
        val pending = checkNotNull(launchReviewOnReturn(model.uiState, manager, { true }) {
            started.complete(Unit)
            delay(100)
            return@launchReviewOnReturn { attempts++ }
        })
        started.await()
        model.open(null)
        pending.join()
        assertTrue(pending.isCancelled)
        assertEquals(0, attempts)
    }

    @Test fun onlyHomeAndHostDetailsAllowPresentation() {
        val peer = TailnetPeer("id", "Test host", null, emptyList(), true, true)
        val host = TraditionalHost("id", "Test")
        val home = NovaScaleNavigationState()
        assertTrue(home.canShowReview())
        assertTrue(home.copy(homeDestination = AppDestination.Host(peer)).canShowReview())
        assertTrue(home.copy(homeDestination = AppDestination.TraditionalHostDetail(host)).canShowReview())
        assertFalse(home.copy(section = AppSection.SETTINGS).canShowReview())
        assertFalse(home.copy(section = AppSection.BROWSER).canShowReview())
        assertFalse(home.copy(editor = SshEditor.Traditional()).canShowReview())
        assertFalse(home.copy(homeDestination = AppDestination.Files(peer)).canShowReview())
        assertFalse(home.copy(homeDestination = AppDestination.Terminal(peer, "session", true)).canShowReview())
        assertFalse(home.copy(homeDestination = AppDestination.Herdr(peer, "session")).canShowReview())
        assertFalse(home.copy(homeDestination = AppDestination.TraditionalHerdr(host, peer, core = true)).canShowReview())
        assertFalse(home.copy(homeDestination = AppDestination.Host(peer),
            desktop = DesktopTarget.discovered(peer, "profile")).canShowReview())
        assertFalse(home.copy(homeDestination = AppDestination.Login).canShowReview())
    }
}
