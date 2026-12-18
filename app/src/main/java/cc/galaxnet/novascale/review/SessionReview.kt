// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.review

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.compose.LifecycleResumeEffect

internal val LocalReviewClock = staticCompositionLocalOf<() -> Long> { SystemClock::elapsedRealtime }

/** Check continuous foreground use only on explicit exit. Never accumulate or charge visits here. */
@Composable
internal fun rememberReviewThreshold(
    controller: Any,
    session: Any?,
    active: Boolean,
    minimumMs: Long = 30_000L,
): () -> Boolean {
    if (!active || session == null) return { false }
    val now = LocalReviewClock.current
    val since = remember(controller, session) { mutableStateOf<Long?>(null) }
    LifecycleResumeEffect(controller, session) {
        since.value = now()
        onPauseOrDispose { since.value = null }
    }
    return { since.value?.let { now() - it >= minimumMs } == true }
}
