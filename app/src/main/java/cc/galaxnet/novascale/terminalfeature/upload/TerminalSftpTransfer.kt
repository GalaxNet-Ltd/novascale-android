/*
 * NovaScale for Android
 * Copyright (C) 2026 NovaScale contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package cc.galaxnet.novascale.terminalfeature.upload

import android.os.ParcelFileDescriptor
import cc.galaxnet.novascale.core.TailnetBackend
import cc.galaxnet.novascale.nativecore.NativeEvent
import cc.galaxnet.novascale.nativecore.NativeSession
import cc.galaxnet.novascale.remote.RemoteConnectionConfig
import cc.galaxnet.novascale.remote.startSshSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private val stagingDirectory = Regex("/tmp/novascale-[0-9a-f]{32}")

/** No file was written, or removal of an incomplete file was acknowledged. */
internal class SftpUploadRejected : Exception()

/** Consumes a staged descriptor. Only the separate, host-pinned SFTP connection is closed here. */
internal suspend fun uploadTerminalSftpFile(
    context: android.content.Context,
    config: RemoteConnectionConfig,
    tailnet: TailnetBackend,
    fingerprint: String,
    descriptor: ParcelFileDescriptor,
    name: String,
    size: Long,
    beforeSend: () -> Unit,
): String = descriptor.use {
    withContext(Dispatchers.IO) {
        require(fingerprint.startsWith("SHA256:"))
        require(validUploadFileName(name))
        require(size in 0L..SFTP_FILE_LIMIT.toLong() && descriptor.statSize == size)
        startSshSession(context, config, tailnet, fingerprint) { request ->
            NativeSession.prepareTerminalTransfer(request, name, size)
        }.use { session ->
            session.awaitTransferEvent("sftp_ready")
            // Revalidate the attachment after authentication. Keep the final check and the
            // nonblocking JNI handoff together on Main so UI navigation cannot interleave.
            withContext(Dispatchers.Main.immediate) {
                beforeSend()
                ensureActive()
                if (!session.uploadTerminalFile(descriptor)) throw SftpUploadRejected()
            }
            val receipt = checkNotNull(session.awaitTransferEvent("herdr_tui_upload").payload)
            if (receipt.opt("rejected") == true) throw SftpUploadRejected()
            val path = checkNotNull(receipt.opt("path") as? String)
            val bytes = receipt.opt("bytes")
            check(receipt.opt("ok") == true && (bytes is Long || bytes is Int) && receipt.optLong("bytes", -1) == size)
            check(stagingDirectory.matches(path.substringBeforeLast('/')) && path.substringAfterLast('/') == name)
            path
        }
    }
}

private suspend fun NativeSession.awaitTransferEvent(expected: String): NativeEvent {
    while (true) {
        currentCoroutineContext().ensureActive()
        val event = pollEvent(100) ?: continue
        when (event.type) {
            expected -> return event
            "connected", "authenticated", "ssh_security_changed" -> continue
            // This connection must never independently prompt for or accept a different host key.
            else -> error("Herdr transfer was not confirmed")
        }
    }
}
