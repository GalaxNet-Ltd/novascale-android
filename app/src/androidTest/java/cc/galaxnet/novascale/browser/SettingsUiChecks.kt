// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.browser

import android.app.Instrumentation
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.LocaleList
import android.os.SystemClock
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.core.view.allViews
import cc.galaxnet.novascale.BuildConfig
import cc.galaxnet.novascale.MainActivity
import cc.galaxnet.novascale.NovaScaleApplication
import cc.galaxnet.novascale.R
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking

/** Complete onboarding on a fresh debug install, then navigate without editing any settings. */
internal object SettingsUiChecks {
    fun run(test: Instrumentation) {
        val app = test.targetContext.applicationContext as NovaScaleApplication
        check(app.packageName.endsWith(".debug"))
        runBlocking {
            if (!app.preferences.onboardingComplete.first()) app.preferences.completeOnboarding()
        }
        val activity = test.startActivitySync(Intent(app, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
        try {
            exercise(test, activity, app)
        } finally {
            test.runOnMainSync { activity.finish() }
        }
    }

    private fun exercise(test: Instrumentation, activity: MainActivity, app: NovaScaleApplication) {
        // On older devices AppLanguage applies the locale inside Compose only.
        val tag = if (Build.VERSION.SDK_INT < 33) runBlocking { app.preferences.appLanguage.first() } else ""
        val labels = if (tag.isEmpty()) activity else activity.createConfigurationContext(
            Configuration(activity.resources.configuration).apply { setLocales(LocaleList.forLanguageTags(tag)) }
        )
        // Read Compose's merged labels and actions on the UI thread. Older Android
        // versions can retain accessibility nodes from a previously visible page.
        fun awaitNode(description: String, scroll: Boolean, match: (SemanticsNode) -> Boolean) {
            val deadline = SystemClock.elapsedRealtime() + 10_000
            var nextScroll = SystemClock.elapsedRealtime() + 500
            while (SystemClock.elapsedRealtime() < deadline) {
                var found = false
                test.runOnMainSync {
                    val root = activity.window.decorView.allViews.filterIsInstance<ViewRootForTest>()
                        .firstOrNull()?.semanticsOwner?.rootSemanticsNode ?: return@runOnMainSync
                    var list: SemanticsNode? = null
                    fun visit(node: SemanticsNode): Boolean {
                        val bounds = node.boundsInRoot
                        if (!bounds.isEmpty && match(node)) return true
                        if (!bounds.isEmpty && SemanticsProperties.VerticalScrollAxisRange in node.config) list = node
                        return node.children.any(::visit)
                    }
                    found = visit(root)
                    if (!found && scroll && SystemClock.elapsedRealtime() >= nextScroll) {
                        list?.let {
                            it.config.getOrNull(SemanticsActions.ScrollBy)?.action?.invoke(0f, it.boundsInRoot.height * .65f)
                        }
                        nextScroll = SystemClock.elapsedRealtime() + 500
                    }
                }
                if (found) return
                Thread.sleep(80)
            }
            error("Missing Settings control $description")
        }
        fun locate(id: Int, scroll: Boolean = true, clickable: Boolean = false, click: Boolean = false) {
            val label = labels.getString(id)
            awaitNode(labels.resources.getResourceEntryName(id), scroll) { node ->
                val config = node.config
                val named = config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true ||
                    config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
                if (!named || !clickable) return@awaitNode named
                val target = generateSequence(node) { it.parent }.firstOrNull {
                    SemanticsActions.OnClick in it.config && SemanticsProperties.Disabled !in it.config
                } ?: return@awaitNode false
                !click || target.config[SemanticsActions.OnClick].action?.invoke() == true
            }
        }
        fun row(id: Int, scroll: Boolean = true) = locate(id, scroll, clickable = true)
        fun open(id: Int, scroll: Boolean = true) = locate(id, scroll, clickable = true, click = true)
        fun back() = test.runOnMainSync { activity.onBackPressedDispatcher.onBackPressed() }

        open(R.string.nav_settings, scroll = false)
        runBlocking { app.billing.manager.awaitReady() }
        val community = app.billing.manager.state.value.communityEdition
        row(if (community) R.string.pro_community_title else R.string.pro_title, scroll = false)
        row(R.string.tailnets_title)
        row(R.string.proxy_title)
        row(R.string.ssh_keys_title)
        open(R.string.section_terminal)
        open(R.string.terminal_appearance, scroll = false)
        locate(R.string.appearance_theme)
        open(R.string.nav_home, scroll = false)
        locate(R.string.home_sessions, scroll = false)
        open(R.string.nav_settings, scroll = false)
        locate(R.string.appearance_theme)
        back()
        row(R.string.terminal_appearance, scroll = false)
        row(R.string.terminal_gestures)
        locate(R.string.ssh_compression)
        locate(R.string.terminal_integration)
        open(R.string.action_back)
        row(R.string.section_terminal, scroll = false)

        open(R.string.background_title)
        locate(R.string.keep_sessions_background, scroll = false)
        locate(R.string.background_battery)
        locate(R.string.alert_setting)
        locate(R.string.background_notification_permission)
        back()
        row(R.string.background_title, scroll = false)

        row(R.string.file_previews)
        row(R.string.app_language)
        awaitNode("app version and build", scroll = true) { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any {
                it.text == "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
            } == true
        }
        open(R.string.versions_title, scroll = false)
        locate(R.string.version_app, scroll = false)
        locate(R.string.version_build)
        locate(R.string.version_tailscale)
        open(R.string.action_back)
        row(R.string.versions_title, scroll = false)
        open(R.string.versions_title, scroll = false)
        locate(R.string.version_app, scroll = false)
        back()
        row(R.string.versions_title, scroll = false)
        if (!BuildConfig.COMMUNITY_BUILD) {
            // These strings exist only in the Play source set.
            for (name in listOf("review_on_play", "review_email")) {
                val id = labels.resources.getIdentifier(name, "string", app.packageName)
                check(id != 0)
                row(id)
            }
        }
        open(R.string.open_source)
        open(R.string.application_license)
        awaitNode("packaged license", scroll = false) { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { "Version 2.0, January 2004" in it.text } == true
        }
        back()
        row(R.string.application_license, scroll = false)
        open(R.string.third_party_notices)
        awaitNode("packaged notices", scroll = false) { node ->
            node.config.getOrNull(SemanticsProperties.Text)?.any { "# Third-party notices" in it.text } == true
        }
        val modules = app.assets.list("legal/play-review").orEmpty().toSet()
        check(modules == if (BuildConfig.COMMUNITY_BUILD) emptySet() else setOf("review", "core-common"))
        for (module in modules) {
            fun read(name: String) = app.assets.open("legal/play-review/$module/$name").use { it.readBytes() }
            val license = read("LICENSE")
            check(license.isNotEmpty() && license.contentEquals(read("third_party_licenses.txt")))
            check(read("third_party_licenses.json").isNotEmpty())
        }
        back()
        row(R.string.third_party_notices, scroll = false)
        open(R.string.action_back)
        row(R.string.open_source, scroll = false)
    }
}
