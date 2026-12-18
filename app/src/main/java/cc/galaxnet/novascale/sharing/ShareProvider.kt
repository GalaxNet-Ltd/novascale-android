// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.sharing

import android.content.ContentProviderClient
import android.content.ContentResolver
import android.content.res.AssetFileDescriptor
import android.net.Uri
import android.os.CancellationSignal
import android.os.DeadObjectException
import java.io.FileNotFoundException

/**
 * A sender can disappear while we are choosing a destination. On Android 13
 * ContentResolver can lose the provider during createCancellationSignal(),
 * before its open/query retry block. An unstable client reports that death
 * to Android even at this stage. Acquire a new client once, for the same URI.
 *
 * Keep the client for the lifetime of the cursor or descriptor. The retry
 * covers opening only. It must never replay a read, local write or upload.
 */
internal inline fun <T : AutoCloseable, R> ContentResolver.readShareResource(
    uri: Uri, signal: CancellationSignal,
    open: (ContentProviderClient) -> T?,
    read: (T) -> R,
): R? {
    repeat(2) { attempt ->
        signal.throwIfCanceled()
        val provider = acquireUnstableContentProviderClient(uri) ?: return null
        provider.use {
            val resource = try {
                open(provider)
            } catch (dead: DeadObjectException) {
                if (attempt != 0) throw dead
                return@repeat
            }
            if (resource != null) return resource.use {
                signal.throwIfCanceled()
                read(resource)
            }
        }
    }
    return null
}

internal inline fun <R : Any> ContentResolver.readShareAsset(
    uri: Uri, signal: CancellationSignal, read: (AssetFileDescriptor) -> R,
): R = readShareResource(uri, signal,
    open = { it.openTypedAssetFileDescriptor(uri, "*/*", null, signal) },
    read = read,
) ?: throw FileNotFoundException()
