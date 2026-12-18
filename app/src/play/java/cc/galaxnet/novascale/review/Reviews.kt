// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.review

import android.app.Activity
import android.content.Context
import androidx.activity.compose.LocalActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.datastore.preferences.preferencesDataStore
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cc.galaxnet.novascale.AppDestination
import cc.galaxnet.novascale.AppSection
import cc.galaxnet.novascale.BuildConfig
import cc.galaxnet.novascale.MainActivity
import cc.galaxnet.novascale.NovaScaleApplication
import cc.galaxnet.novascale.NovaScaleNavigationModel
import cc.galaxnet.novascale.NovaScaleNavigationState
import cc.galaxnet.novascale.TerminalWindowActivity
import com.google.android.play.core.review.ReviewManagerFactory
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine

private val Context.reviewStore by preferencesDataStore(name = "review")

internal fun Context.rateManager() = RateManager(applicationContext.reviewStore, BuildConfig.VERSION_NAME)

internal fun NovaScaleNavigationState.canShowReview(): Boolean =
    section == AppSection.HOME && editor == null && desktop == null &&
        (destination == null || destination is AppDestination.Host || destination is AppDestination.TraditionalHostDetail)

// Capture the completed navigation synchronously. System Back can bypass onUserInteraction.
internal fun CoroutineScope.launchReviewOnReturn(
    navigation: StateFlow<NovaScaleNavigationState>,
    manager: RateManager,
    canPresent: () -> Boolean,
    prepare: suspend () -> () -> Unit,
): Job? {
    val returnedTo = navigation.value
    if (!returnedTo.canShowReview()) return null
    return launch {
        val pending = coroutineContext.job
        val observer = launch {
            navigation.first { it !== returnedTo }
            pending.cancel()
        }
        try {
            // Recheck even if the observer has not run yet or the same host was reopened.
            manager.completedWork({ navigation.value === returnedTo && canPresent() }, prepare)
        } finally {
            observer.cancel()
        }
    }
}

@Composable
internal fun rememberReviewOnReturn(navigation: NovaScaleNavigationModel, blocked: Boolean): (() -> Unit)? {
    val activity = LocalActivity.current as? MainActivity ?: return null
    if (BuildConfig.DEBUG || activity is TerminalWindowActivity) return null
    val app = activity.application as NovaScaleApplication
    // Showing an upgrade sheet also resets ongoing session timers and cancels a pending return.
    val paywall by app.billing.manager.request.collectAsStateWithLifecycle()
    if (paywall != null) return null
    val scope = rememberCoroutineScope()
    val blockedNow by rememberUpdatedState(blocked)
    return remember(activity, navigation) {
        val manager = app.rateManager()
        fun canPresent(): Boolean =
            !blockedNow &&
                app.billing.manager.request.value == null && app.terminalAlerts.banner.value == null &&
                activity.lifecycle.currentState == Lifecycle.State.RESUMED &&
                !activity.isFinishing && !activity.isDestroyed && activity.hasWindowFocus() &&
                ViewCompat.getRootWindowInsets(activity.window.decorView)
                    ?.isVisible(WindowInsetsCompat.Type.ime()) == false

        val onReturn: () -> Unit = {
            activity.pendingReview?.cancel()
            activity.pendingReview = scope.launchReviewOnReturn(navigation.uiState, manager, ::canPresent) {
                prepareReview(activity)
            }
        }
        onReturn
    }
}

// The ReviewInfo is short-lived. Only the still-active coroutine can consume it, exactly once.
private suspend fun prepareReview(activity: Activity): () -> Unit {
    val manager = ReviewManagerFactory.create(activity.applicationContext)
    val info = suspendCancellableCoroutine { continuation ->
        manager.requestReviewFlow().addOnCompleteListener { task ->
            if (task.isSuccessful) continuation.resume(task.result)
            else continuation.resumeWithException(task.exception ?: IllegalStateException())
        }
    }
    return { manager.launchReviewFlow(activity, info) }
}
