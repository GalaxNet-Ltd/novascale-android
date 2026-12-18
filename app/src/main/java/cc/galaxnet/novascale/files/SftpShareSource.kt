// Copyright (C) 2026 NovaScale contributors. SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.files

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import cc.galaxnet.novascale.sharing.readShareAsset
import java.io.File
import java.io.InputStream
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** A sender can supply a pipe or a subsection of a larger file. Read exactly that asset.
 * The staged copy is unlinked before the first byte and never crosses JNI as a byte array. */
internal class SftpShareSource {
    private val signal = CancellationSignal()
    private val stream = AtomicReference<InputStream?>()
    @Volatile var lastProgress = SystemClock.elapsedRealtime()
        private set
    var job: Job? = null

    fun cancel() {
        job?.cancel()
        // A provider can block in open or read without observing coroutine cancellation.
        val scope = CoroutineScope(Dispatchers.IO)
        scope.launch { runCatching { signal.cancel() } }
        scope.launch { runCatching { stream.getAndSet(null)?.close() } }
    }

    suspend fun read(
        context: Context, uri: Uri,
        progress: suspend (Long) -> Unit,
        send: suspend (ParcelFileDescriptor, Long) -> Unit,
    ) {
        check(uri.scheme == "content" && !uri.authority.isNullOrBlank() && context.checkUriPermission(
            uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION,
        ) == PackageManager.PERMISSION_GRANTED)
        val file = File.createTempFile("share-", ".tmp", context.cacheDir)
        try {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                val total = file.outputStream().use { output ->
                    check(file.delete())
                    // Decline oversized inputs without asking Android to evict other apps' caches.
                    val available = android.os.StatFs(context.cacheDir.path).availableBytes - 16L * 1024 * 1024
                    context.contentResolver.readShareAsset(uri, signal) { asset ->
                        val length = asset.declaredLength
                        asset.createInputStream().use { input ->
                            stream.set(input)
                            try {
                                val buffer = ByteArray(128 * 1024)
                                var bytes = 0L
                                var reported = lastProgress
                                while (true) {
                                    kotlin.coroutines.coroutineContext.ensureActive()
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    check(count > 0 && bytes + count <= available)
                                    output.write(buffer, 0, count)
                                    bytes += count
                                    lastProgress = SystemClock.elapsedRealtime()
                                    if (lastProgress - reported >= 200) {
                                        progress(bytes)
                                        reported = lastProgress
                                    }
                                }
                                check(length < 0L || length == bytes)
                                if (asset.parcelFileDescriptor.canDetectErrors()) asset.parcelFileDescriptor.checkError()
                                bytes
                            } finally {
                                stream.set(null)
                            }
                        }
                    }
                }
                kotlin.coroutines.coroutineContext.ensureActive()
                check(fd.statSize == total)
                send(fd, total)
            }
        } finally {
            file.delete()
        }
    }
}
