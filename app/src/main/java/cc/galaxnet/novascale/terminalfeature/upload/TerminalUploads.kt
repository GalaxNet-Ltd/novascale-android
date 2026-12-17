/*
 * NovaScale for Android
 * Copyright (C) 2026 NovaScale contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package cc.galaxnet.novascale.terminalfeature.upload

import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.core.TailnetBackend
import cc.galaxnet.novascale.nativecore.NativeSession
import cc.galaxnet.novascale.remote.RemoteConnectionConfig
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

internal const val CORE_AND_IMAGE_LIMIT = 8 * 1024 * 1024
internal const val SFTP_FILE_LIMIT = 64 * 1024 * 1024

/** Connection secrets stay with the running transfer and never enter the picker or receipt. */
internal sealed class TerminalUploadRoute(val session: NativeSession) {
    class Core(
        session: NativeSession, val coreId: String, val terminalId: String,
        val machineCoreId: String?, val epoch: Long,
    ) : TerminalUploadRoute(session)
    class Sftp(
        session: NativeSession, val config: RemoteConnectionConfig, val tailnet: TailnetBackend,
        val fingerprint: String,
    ) : TerminalUploadRoute(session)
}

internal data class TerminalUploadState(
    val busy: Boolean = false,
    val path: String? = null,
    val error: Int? = null,
)

internal fun validUploadPath(path: String): Boolean =
    path.startsWith('/') && path.toByteArray().size in 2..4095 &&
        path.none { it.isISOControl() || it.category == CharCategory.FORMAT || it == '\u2028' || it == '\u2029' }

internal fun validUploadFileName(name: String): Boolean =
    name.isNotBlank() && name != "." && name != ".." && name.toByteArray().size <= 255 &&
        name.none { it.isISOControl() || it.category == CharCategory.FORMAT || it == '/' || it == '\\' ||
            it == '\u2028' || it == '\u2029' }

internal class UploadTooLarge : Exception()

/** The provider's size is advisory. Always enforce the limit while copying streamed documents. */
internal fun stageCoreDocument(source: InputStream, destination: OutputStream, checkActive: () -> Unit): Long =
    stageTerminalFile(source, destination, CORE_AND_IMAGE_LIMIT, checkActive)

internal fun stageTerminalFile(source: InputStream, destination: OutputStream, limit: Int,
                              checkActive: () -> Unit): Long {
    val buffer = ByteArray(64 * 1024)
    var count = 0L
    while (true) {
        checkActive()
        val read = source.read(buffer)
        if (read < 0) return count
        check(read > 0)
        count += read
        if (count > limit) throw UploadTooLarge()
        destination.write(buffer, 0, read)
    }
}

internal fun coreUploadReceipt(receipt: JSONObject, size: Long): TerminalUploadState {
    val path = (receipt.opt("path") as? String)?.takeIf(::validUploadPath)
    val bytes = receipt.opt("bytes")
    return if (receipt.opt("ok") == true && path != null && (bytes is Long || bytes is Int) &&
        receipt.optLong("bytes", -1L) == size) TerminalUploadState(path = path)
    else TerminalUploadState(error = R.string.herdr_core_upload_unknown)
}

private class StaleUpload : Exception()

/** A picker and its single transfer stay bound to the original authenticated viewer. */
internal class TerminalUploads<T : Any>(
    private val app: Context,
    private val scope: CoroutineScope,
    private val resolve: (T) -> TerminalUploadRoute?,
) {
    private enum class Source { Document, ClipboardImage, ClipboardFile }

    private class Transfer(val id: Long, val route: TerminalUploadRoute, val kind: Source) {
        val result = CompletableDeferred<JSONObject>()
        val signal = CancellationSignal()
        val source = AtomicReference<InputStream?>()
        var job: Job? = null
        @Volatile var staged = false
        @Volatile var sent = false
        @Volatile var cancelled = false
        var image = kind == Source.ClipboardImage
        val limit get() = if (!image && route is TerminalUploadRoute.Sftp) SFTP_FILE_LIMIT else CORE_AND_IMAGE_LIMIT
    }

    private val mutable = MutableStateFlow(TerminalUploadState())
    val state = mutable.asStateFlow()
    private var confirmedTarget: T? = null
    fun targetFor(receipt: TerminalUploadState): T? =
        confirmedTarget.takeIf { receipt === mutable.value && receipt.path != null }

    private var serial = 0L
    private var pending: Transfer? = null
    private var picker: Pair<String, T>? = null

    /** Only the random handle enters saved Activity state. Process death invalidates a selection. */
    fun beginPicker(target: T): String {
        val token = java.util.UUID.randomUUID().toString()
        picker = token to target
        return token
    }

    fun picked(token: String?, uri: Uri?) {
        val request = picker?.takeIf { it.first == token }
        if (request != null) picker = null
        if (uri != null) upload(request?.second, uri, Source.Document)
    }

    fun clipboardImage(target: T?, uri: Uri?) {
        if (pending != null) return
        if (uri?.scheme != "content") {
            mutable.value = TerminalUploadState(error = R.string.herdr_upload_clipboard_invalid)
            return
        }
        upload(target, uri, Source.ClipboardImage)
    }

    fun clipboardAttachment(target: T?, uri: Uri?, image: Boolean) {
        if (pending != null) return
        if (uri?.scheme != "content" || uri.authority.isNullOrEmpty()) {
            mutable.value = TerminalUploadState(error = R.string.terminal_clipboard_unsupported)
            return
        }
        upload(target, uri, if (image) Source.ClipboardImage else Source.ClipboardFile)
    }

    private fun upload(target: T?, uri: Uri, kind: Source) {
        if (pending != null) return
        val route = target?.let(resolve)
        if (target == null || route == null || uri.scheme != "content") {
            mutable.value = TerminalUploadState(error = R.string.herdr_core_upload_stale)
            return
        }
        val transfer = Transfer(++serial, route, kind)
        confirmedTarget = null
        pending = transfer
        mutable.value = TerminalUploadState(busy = true)
        // A blocked provider read does not observe coroutine cancellation. The deadline must
        // cancel the provider signal and close its stream independently of that read.
        val timer = scope.launch {
            // An SSH upload establishes a separate SFTP connection and permits two minutes for the write.
            delay(if (route is TerminalUploadRoute.Sftp) 180_000L else 60_000L)
            if (pending === transfer) {
                this@TerminalUploads.cancel()
                mutable.value = failure(transfer)
            }
        }
        transfer.job = scope.launch {
            try {
                val receipt = stageAndSend(transfer, uri, target)
                if (pending === transfer) {
                    confirmedTarget = target.takeIf { receipt.path != null }
                    mutable.value = receipt
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: UploadTooLarge) {
                if (pending === transfer) mutable.value = TerminalUploadState(error =
                    if (transfer.limit == SFTP_FILE_LIMIT) R.string.herdr_upload_tui_size else R.string.herdr_core_upload_size)
            } catch (_: InvalidClipboardImage) {
                if (pending === transfer) mutable.value = TerminalUploadState(error = R.string.herdr_upload_image_invalid)
            } catch (_: StaleUpload) {
                if (pending === transfer) mutable.value = TerminalUploadState(error = R.string.herdr_core_upload_stale)
            } catch (_: SftpUploadRejected) {
                if (pending === transfer) mutable.value = TerminalUploadState(error = R.string.herdr_upload_tui_failed)
            } catch (_: Exception) {
                if (pending === transfer) mutable.value = failure(transfer)
            } finally {
                timer.cancel()
                if (pending === transfer) pending = null
            }
        }
    }

    private fun failure(transfer: Transfer) = TerminalUploadState(error = when {
        transfer.sent -> R.string.herdr_core_upload_unknown
        !transfer.staged && transfer.kind != Source.Document -> R.string.terminal_clipboard_unsupported
        transfer.staged && transfer.route is TerminalUploadRoute.Sftp -> R.string.herdr_upload_tui_failed
        else -> R.string.herdr_core_upload_failed
    })

    private suspend fun stageAndSend(transfer: Transfer, uri: Uri, target: T): TerminalUploadState =
        withContext(Dispatchers.IO) {
            val resolver = app.contentResolver
            if (transfer.kind == Source.ClipboardFile) {
                // Files may advertise only text/uri-list. Query the provider on the IO worker.
                val mime = resolver.getType(uri)
                require(mime?.startsWith("vnd.android.cursor.") != true)
                transfer.image = mime?.startsWith("image/", ignoreCase = true) == true
                ensureActive()
            }
            // Clipboard providers frequently omit the document columns. Decode the stream itself.
            val name = if (transfer.image) "clipboard-${java.util.UUID.randomUUID()}.png"
            else resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null, null, null, transfer.signal)?.use { cursor ->
                check(cursor.moveToFirst())
                val size = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (size >= 0 && !cursor.isNull(size) && cursor.getLong(size) > transfer.limit) throw UploadTooLarge()
                cursor.getString(cursor.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
            } ?: error("No document name")
            require(validUploadFileName(name))
            val file = File.createTempFile("terminal-upload-", ".tmp", app.cacheDir)
            try {
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
                    val size = file.outputStream().use { destination ->
                        // Unlink before copying any bytes. A crash must leave no readable staging file.
                        check(file.delete())
                        checkNotNull(resolver.openAssetFileDescriptor(uri, "r", transfer.signal)).use { asset ->
                            asset.createInputStream().use { source ->
                                transfer.source.set(source)
                                try {
                                    if (transfer.image) {
                                        prepareClipboardImage(source, destination, {
                                            destination.channel.truncate(0L)
                                        }) { ensureActive() }
                                    } else stageTerminalFile(source, destination, transfer.limit) { ensureActive() }
                                }
                                finally { transfer.source.set(null) }
                            }
                        }
                    }
                    transfer.staged = true
                    fun validate() {
                        if (pending !== transfer || resolve(target)?.session !== transfer.route.session) throw StaleUpload()
                    }
                    withContext(Dispatchers.Main.immediate) { validate() }
                    val route = transfer.route
                    if (route is TerminalUploadRoute.Sftp) {
                        val path = uploadTerminalSftpFile(app, route.config, route.tailnet, route.fingerprint, descriptor, name, size) {
                            validate()
                            transfer.sent = true
                        }
                        check(validUploadPath(path))
                        return@withContext TerminalUploadState(path = path)
                    }
                    synchronized(transfer) {
                        ensureActive()
                        // Commit to handoff before the final cancellation check. A simultaneous
                        // cancel must either prevent JNI or report an uncertain remote result.
                        transfer.sent = true
                        if (transfer.cancelled) {
                            transfer.sent = false
                            throw CancellationException()
                        }
                        check(route is TerminalUploadRoute.Core)
                        if (!route.session.uploadHerdrCore(descriptor, route.coreId, route.terminalId, route.machineCoreId,
                            route.epoch, transfer.id, name)) {
                            transfer.sent = false
                            error("Upload request rejected")
                        }
                    }
                    coreUploadReceipt(transfer.result.await(), size)
                }
            } finally { file.delete() }
        }

    fun complete(payload: JSONObject) {
        val transfer = pending ?: return
        if (transfer.id == payload.optLong("requestId", -1L)) transfer.result.complete(payload)
    }

    private fun abort(transfer: Transfer) {
        transfer.cancelled = true
        scope.launch(Dispatchers.IO) {
            runCatching { transfer.signal.cancel() }
            runCatching { transfer.source.getAndSet(null)?.close() }
            synchronized(transfer) {
                if (transfer.sent && transfer.route is TerminalUploadRoute.Core) {
                    transfer.route.session.cancelHerdrCoreUpload(transfer.id)
                }
            }
        }
    }

    fun cancel() {
        val transfer = pending ?: return
        pending = null
        abort(transfer)
        transfer.job?.cancel()
        mutable.value = if (transfer.sent) failure(transfer) else TerminalUploadState()
    }

    fun disconnected() {
        picker = null
        if (pending != null) cancel() else dismiss()
    }

    fun dismiss() {
        if (pending == null) {
            confirmedTarget = null
            mutable.value = TerminalUploadState()
        }
    }
}
