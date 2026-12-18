/*
 * NovaScale for Android
 * Copyright (C) 2026 NovaScale contributors
 *
 * SPDX-License-Identifier: Apache-2.0
 */
package cc.galaxnet.novascale

import android.content.res.AssetManager
import androidx.annotation.StringRes
import java.net.URI

internal enum class PackagedLegalDocument(
    @StringRes val titleRes: Int,
    val assetPath: String,
) {
    APPLICATION_LICENSE(
        titleRes = R.string.application_license,
        assetPath = "legal/Apache-2.0.txt",
    ),
    THIRD_PARTY_NOTICES(
        titleRes = R.string.third_party_notices,
        assetPath = "legal/THIRD_PARTY_NOTICES.md",
    ),
}

// Paginate by lines so opening the notices never lays out the entire SDK license collection.
internal fun PackagedLegalDocument.sections(assets: AssetManager): List<String> = buildList {
    fun appendFile(path: String) {
        assets.open(path).bufferedReader().useLines { lines ->
            lines.chunked(48).forEach { add(it.joinToString("\n")) }
        }
    }
    appendFile(assetPath)
    if (this@sections == PackagedLegalDocument.THIRD_PARTY_NOTICES && !BuildConfig.COMMUNITY_BUILD) {
        // In both pinned AARs LICENSE and third_party_licenses.txt are byte-identical.
        for (module in listOf("review", "core-common")) {
            add("com.google.android.play:$module")
            appendFile("legal/play-review/$module/LICENSE")
        }
    }
}

internal fun validReleaseWebUrl(rawUrl: String): String? {
    val value = rawUrl.trim()
    val uri = runCatching { URI(value) }.getOrNull() ?: return null
    return value.takeIf {
        uri.scheme.equals("https", ignoreCase = true) &&
            !uri.host.isNullOrBlank() &&
            uri.userInfo == null
    }
}
