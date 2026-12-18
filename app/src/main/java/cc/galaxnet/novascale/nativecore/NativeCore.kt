/*
 * NovaScale for Android
 * Copyright (C) 2026 NovaScale contributors
 *
 * SPDX-License-Identifier: Apache-2.0
 */
package cc.galaxnet.novascale.nativecore

import android.util.Base64
import cc.galaxnet.novascale.core.TerminalSnapshotDecoder
import cc.galaxnet.novascale.core.GhosttySnapshotParser
import cc.galaxnet.novascale.core.TerminalRenderSnapshot
import java.util.UUID
import org.json.JSONObject

/** Rust JNI entry points for SSH, SFTP and Herdr. DesktopNative encapsulates the desktop bridge. */
internal object NativeCore {
    init {
        System.loadLibrary("nova_core")
    }

    @JvmStatic external fun nativeBuildInfo(): String
    @JvmStatic external fun nativeSshKey(algorithm: String, input: ByteArray, passphrase: ByteArray): ByteArray
    @JvmStatic external fun nativeStartManaged(fd: Int, kind: String, request: String, privateKey: ByteArray): String
    @JvmStatic external fun nativeStartSsh(fd: Int, request: String): String
    @JvmStatic external fun nativeProbeShell(sessionId: Long, sequence: Long): Int
    @JvmStatic external fun nativeCancelShellProbe(sessionId: Long, sequence: Long)
    @JvmStatic external fun nativeStartSftp(fd: Int, request: String): String
    @JvmStatic external fun nativeStartHerdr(fd: Int, request: String): String
    @JvmStatic external fun nativeHerdrCoreUpload(sessionId: Long, fd: Int, metadata: String): Boolean
    @JvmStatic external fun nativeHerdrTuiUpload(sessionId: Long, fd: Int): Boolean
    @JvmStatic external fun nativePollEvent(sessionId: Long, timeoutMs: Int): String
    @JvmStatic external fun nativeSendCommand(sessionId: Long, command: String): Boolean
    @JvmStatic external fun nativeFrame(sessionId: Long, frameRevision: Long, imageRevision: Long): ByteArray
    @JvmStatic external fun nativeHerdrFrameWithEpoch(sessionId: Long, frameRevision: Long, imageRevision: Long): ByteArray
    @JvmStatic external fun nativeSnapshot(sessionId: Long): ByteArray
    @JvmStatic external fun nativeSnapshotWithImages(sessionId: Long, imageRevision: Long): ByteArray
    @JvmStatic external fun nativeHerdrSnapshotWithEpoch(sessionId: Long, imageRevision: Long): ByteArray
    /** Local-only, on a worker thread. Zero refreshes, +1 goes older and -1 newer. Empty query clears. */
    @JvmStatic external fun nativeTerminalSearch(
        sessionId: Long, epoch: Long, owner: Long, query: String, direction: Int,
    ): ByteArray
    @JvmStatic external fun nativeTerminalProbe(): ByteArray
    @JvmStatic external fun nativeTerminalGraphicsProbe(commands: String, scroll: Int): ByteArray
    @JvmStatic external fun nativeRelease(sessionId: Long)
    @JvmStatic external fun nativeRequestClose(sessionId: Long)
}

internal sealed interface SshAuthentication {
    fun toJson(): JSONObject

    data object None : SshAuthentication {
        override fun toJson() = JSONObject().put("type", "none")
    }

    data class ManagedKey(val fingerprint: String) : SshAuthentication {
        override fun toJson() = JSONObject().put("type", "managed_key").put("fingerprint", fingerprint)
    }

    data class Password(val password: String) : SshAuthentication {
        override fun toString() = "Password(redacted)"
        override fun toJson() = JSONObject()
            .put("type", "password")
            .put("password", password)
    }

    data class PrivateKey(
        val privateKey: String,
        val passphrase: String? = null,
    ) : SshAuthentication {
        override fun toString() = "PrivateKey(redacted)"
        override fun toJson() = JSONObject()
            .put("type", "private_key")
            .put("private_key", privateKey)
            .apply { passphrase?.let { put("passphrase", it) } }
    }
}

internal data class NativeSessionRequest(
    val host: String,
    val username: String,
    val authentication: SshAuthentication,
    val expectedHostKey: String? = null,
    val terminal: String = "xterm-256color",
    val columns: Int = 80,
    val rows: Int = 24,
    val terminalTheme: NativeTerminalTheme? = null,
    val shellOptions: ShellOptions? = null,
    val compression: Boolean = true,
) {
    fun withTerminal(columns: Int, rows: Int, theme: NativeTerminalTheme?, options: ShellOptions? = null) =
        copy(columns = columns.coerceIn(20, 500), rows = rows.coerceIn(5, 300),
            terminalTheme = theme, shellOptions = options)

    fun toJson(): String = JSONObject()
        .put("host", host)
        .put("username", username)
        .put("authentication", authentication.toJson())
        .put("compression", compression)
        .put("terminal", terminal)
        .put("columns", columns)
        .put("rows", rows)
        .apply { shellOptions?.takeIf { it.enabled }?.let { put("shellOptions", it.toRequestJson()) } }
        .apply { terminalTheme?.let { put("terminalTheme", it.toJson()) } }
        .apply { expectedHostKey?.let { put("expectedHostKey", it) } }
        .toString()
}

internal data class NativeTerminalTheme(
    val foregroundRgb: Int,
    val backgroundRgb: Int,
    val cursorRgb: Int,
    val ansiRgb: List<Int>,
) {
    init {
        require(ansiRgb.size == 16)
        require(listOf(foregroundRgb, backgroundRgb, cursorRgb).plus(ansiRgb).all { it in 0..0x00ffffff })
    }

    fun toJson(): JSONObject = JSONObject()
        .put("foreground", foregroundRgb)
        .put("background", backgroundRgb)
        .put("cursor", cursorRgb)
        .put("ansi", org.json.JSONArray(ansiRgb))
}

internal class NativeSession private constructor(val id: Long) : AutoCloseable {
    private val snapshotDecoder = TerminalSnapshotDecoder()
    private val pendingKey = java.util.concurrent.atomic.AtomicReference<AutoCloseable?>()

    fun watchPendingKey(registration: AutoCloseable) {
        pendingKey.set(registration)
    }

    private fun releasePendingKey() {
        pendingKey.getAndSet(null)?.close()
    }

    fun pollEvent(timeoutMs: Int = 1_000): NativeEvent? {
        val raw = NativeCore.nativePollEvent(id, timeoutMs)
        val event = raw.takeIf(String::isNotEmpty)?.let(::NativeEvent) ?: return null
        when (event.type) {
            "authenticated", "error", "closed", "host_key_changed", "host_key_unknown",
            "event_stream_closed" -> releasePendingKey()
        }
        return event
    }

    fun sendInput(value: ByteArray, shellEpoch: Long = 0): Boolean = send(
        JSONObject()
            .put("type", "input")
            .put("shell_epoch", shellEpoch)
            .put("base64", Base64.encodeToString(value, Base64.NO_WRAP)),
    )

    fun setShellFocus(focused: Boolean, shellEpoch: Long): Boolean = send(
        JSONObject().put("type", "shell_focus").put("focused", focused).put("shell_epoch", shellEpoch),
    )

    /** IO thread only. Null means an obsolete or cancelled attachment. */
    fun probeShell(sequence: Long): Boolean? = when (NativeCore.nativeProbeShell(id, sequence)) {
        1 -> true
        -1 -> false
        else -> null
    }

    fun cancelShellProbe(sequence: Long) = NativeCore.nativeCancelShellProbe(id, sequence)

    /** Cancel and release an SSH shell without queueing behind a blocked PTY write. */
    fun releaseShell() {
        releasePendingKey()
        NativeCore.nativeRelease(id)
    }

    fun selectShell(target: ShellTarget, create: Boolean = false): Boolean =
        send(target.toJson().put("type", "shell_select").put("create", create))

    /** The epoch belongs to the displayed Herdr frame, not the latest metadata event. */
    fun sendHerdrInput(value: ByteArray, targetEpoch: Long): Boolean = send(
        JSONObject()
            .put("type", "input")
            .put("base64", Base64.encodeToString(value, Base64.NO_WRAP))
            .put("herdr_target_epoch", targetEpoch),
    )

    fun attachHerdr(name: String, existingOnly: Boolean = false): Boolean = send(
        JSONObject().put("type", "herdr_attach").put("session_name", name).put("existing_only", existingOnly),
    )

    fun attachHerdrCore(coreId: String, terminalId: String, machineCoreId: String? = null, epoch: Long = 0L): Boolean = send(
        JSONObject().put("type", "herdr_core_attach").put("coreId", coreId).put("terminalId", terminalId)
            .put("machineCoreId", machineCoreId).put("epoch", epoch),
    )

    fun createHerdrCore(coreId: String, name: String? = null, cwd: String? = null, spaceId: String? = null,
        epoch: Long = 0L): Boolean = send(
        JSONObject().put("type", "herdr_core_create").put("coreId", coreId).put("epoch", epoch)
            .put("name", name).put("cwd", cwd).put("spaceId", spaceId),
    )

    /** Serialize before the one-way FD transfer. Rust owns the descriptor on every return path. */
    fun uploadHerdrCore(descriptor: android.os.ParcelFileDescriptor, coreId: String, terminalId: String,
        machineCoreId: String?, epoch: Long, requestId: Long, name: String): Boolean {
        val metadata = JSONObject().put("coreId", coreId).put("terminalId", terminalId)
            .put("machineCoreId", machineCoreId).put("epoch", epoch).put("requestId", requestId)
            .put("name", name).toString()
        return NativeCore.nativeHerdrCoreUpload(id, descriptor.detachFd(), metadata)
    }

    fun cancelHerdrCoreUpload(requestId: Long): Boolean = send(
        JSONObject().put("type", "herdr_core_upload_cancel").put("requestId", requestId),
    )

    /** Nonblocking, one-shot handoff to the shared SFTP uploader. Keep the original JNI name for compatibility. */
    fun uploadTerminalFile(descriptor: android.os.ParcelFileDescriptor): Boolean =
        NativeCore.nativeHerdrTuiUpload(id, descriptor.detachFd())

    fun resumeHerdr(): Boolean = send(JSONObject().put("type", "herdr_resume"))

    fun probeHerdr(nonce: String): Boolean = send(JSONObject().put("type", "herdr_probe").put("nonce", nonce))

    fun setHerdrDisplay(improveTextContrast: Boolean, focused: Boolean): Boolean = send(
        JSONObject().put("type", "herdr_display").put("improve_text_contrast", improveTextContrast).put("focused", focused),
    )

    fun sendHerdrAction(requestId: Long, bootId: String, method: String, targetId: String, label: String?): Boolean = send(
        JSONObject().put("type", "herdr_action").put("request_id", requestId).put("boot_id", bootId)
            .put("action", JSONObject().put("method", method).put("target_id", targetId).apply {
                label?.let { put("label", it) }
            }),
    )

    fun resize(columns: Int, rows: Int, cellWidth: Int = 8, cellHeight: Int = 16): Boolean = send(
        JSONObject()
            .put("type", "resize")
            .put("columns", columns)
            .put("rows", rows)
            .put("cell_width", cellWidth)
            .put("cell_height", cellHeight),
    )

    fun scrollTerminal(rows: Int): Boolean = send(
        JSONObject()
            .put("type", "terminal_scroll")
            .put("rows", rows),
    )

    fun setTerminalTheme(theme: NativeTerminalTheme): Boolean = send(
        JSONObject()
            .put("type", "terminal_theme")
            .put("foreground", theme.foregroundRgb)
            .put("background", theme.backgroundRgb)
            .put("cursor", theme.cursorRgb)
            .put("ansi", org.json.JSONArray(theme.ansiRgb)),
    )

    fun terminalSnapshot(): TerminalRenderSnapshot = readSnapshot {
        snapshotDecoder.parse(NativeCore.nativeFrame(id, snapshotDecoder.frameRevision, snapshotDecoder.imageRevision))
    }

    private fun <T> readSnapshot(read: () -> T): T = synchronized(snapshotDecoder) {
        try {
            read()
        } catch (_: IllegalArgumentException) {
            // Retry once with a full frame, even if the remote terminal is idle.
            // Invalid packets never become the next incremental baseline.
            snapshotDecoder.reset()
            read()
        }
    }

    /** Epoch and pixels are sampled together by Rust while holding the terminal lock. */
    fun herdrTerminalSnapshot(fresh: Boolean = false): Pair<TerminalRenderSnapshot, Long?> = readSnapshot {
        if (fresh) snapshotDecoder.reset()
        val bytes = NativeCore.nativeHerdrFrameWithEpoch(id, snapshotDecoder.frameRevision, snapshotDecoder.imageRevision)
        require(bytes.size > java.lang.Long.BYTES) { "Invalid Herdr snapshot" }
        val epoch = java.nio.ByteBuffer.wrap(bytes, 0, java.lang.Long.BYTES)
            .order(java.nio.ByteOrder.LITTLE_ENDIAN).long
        require(epoch >= 0) { "Invalid Herdr target epoch" }
        snapshotDecoder.parse(bytes.copyOfRange(java.lang.Long.BYTES, bytes.size)) to epoch.takeIf { it != 0L }
    }

    fun list(path: String, requestId: String = UUID.randomUUID().toString()): String {
        check(send(
            JSONObject()
                .put("type", "sftp_list")
                .put("request_id", requestId)
                .put("path", path),
        )) { "Native SFTP session is closed" }
        return requestId
    }

    fun read(path: String, requestId: String = UUID.randomUUID().toString()): String {
        check(send(
            JSONObject()
                .put("type", "sftp_read")
                .put("request_id", requestId)
                .put("path", path),
        )) { "Native SFTP session is closed" }
        return requestId
    }

    fun write(
        path: String,
        content: ByteArray,
        requestId: String = UUID.randomUUID().toString(),
    ): String {
        check(send(
            JSONObject()
                .put("type", "sftp_write")
                .put("request_id", requestId)
                .put("path", path)
                .put("base64", Base64.encodeToString(content, Base64.NO_WRAP)),
        )) { "Native SFTP session is closed" }
        return requestId
    }

    fun createDirectory(path: String, requestId: String = UUID.randomUUID().toString()): String {
        check(send(
            JSONObject()
                .put("type", "sftp_create_directory")
                .put("request_id", requestId)
                .put("path", path),
        )) { "Native SFTP session is closed" }
        return requestId
    }

    fun createFile(path: String, requestId: String = UUID.randomUUID().toString()): String {
        check(send(
            JSONObject()
                .put("type", "sftp_create_file")
                .put("request_id", requestId)
                .put("path", path),
        )) { "Native SFTP session is closed" }
        return requestId
    }

    fun rename(
        sourcePath: String,
        destinationPath: String,
        requestId: String = UUID.randomUUID().toString(),
    ): String {
        check(send(
            JSONObject()
                .put("type", "sftp_rename")
                .put("request_id", requestId)
                .put("source_path", sourcePath)
                .put("destination_path", destinationPath),
        )) { "Native SFTP session is closed" }
        return requestId
    }

    fun delete(
        path: String,
        directory: Boolean,
        requestId: String = UUID.randomUUID().toString(),
    ): String {
        check(send(
            JSONObject()
                .put("type", "sftp_delete")
                .put("request_id", requestId)
                .put("path", path)
                .put("directory", directory),
        )) { "Native SFTP session is closed" }
        return requestId
    }

    /**
     * Transfers ownership of [localFd] to Rust, including when enqueueing the command fails.
     * The caller must detach the descriptor from its ParcelFileDescriptor and never close it.
     */
    fun upload(
        path: String,
        localFd: Int,
        totalBytes: Long?,
        requestId: String = UUID.randomUUID().toString(),
        reviewedDirectory: String? = null,
    ): String {
        check(send(
            JSONObject()
                .put("type", "sftp_upload")
                .put("reviewed_directory", reviewedDirectory)
                .put("request_id", requestId)
                .put("path", path)
                .put("local_fd", localFd)
                .apply { totalBytes?.let { put("total_bytes", it) } },
        )) { "Native SFTP session is closed" }
        return requestId
    }

    /**
     * Transfers ownership of [localFd] to Rust, including when enqueueing the command fails.
     * The caller must detach the descriptor from its ParcelFileDescriptor and never close it.
     */
    fun download(
        path: String,
        localFd: Int,
        requestId: String = UUID.randomUUID().toString(),
    ): String {
        check(send(
            JSONObject()
                .put("type", "sftp_download")
                .put("request_id", requestId)
                .put("path", path)
                .put("local_fd", localFd),
        )) { "Native SFTP session is closed" }
        return requestId
    }

    fun cancelSftpTransfer(requestId: String): Boolean = send(
        JSONObject()
            .put("type", "sftp_cancel_transfer")
            .put("request_id", requestId),
    )

    override fun close() {
        releasePendingKey()
        send(JSONObject().put("type", "close"))
        NativeCore.nativeRelease(id)
    }

    /** Signals cancellation immediately; resource disposal remains on the IO dispatcher. */
    fun requestClose() = NativeCore.nativeRequestClose(id)

    private fun send(command: JSONObject): Boolean =
        NativeCore.nativeSendCommand(id, command.toString())

    /** Captures only metadata for managed keys. All serialization precedes descriptor handoff. */
    class PreparedStart internal constructor(private val kind: String, private val json: String) {
        init { NativeCore.nativeBuildInfo() }

        operator fun invoke(fd: Int): NativeSession = parseStart(when (kind) {
            "ssh" -> NativeCore.nativeStartSsh(fd, json)
            "sftp" -> NativeCore.nativeStartSftp(fd, json)
            else -> NativeCore.nativeStartHerdr(fd, json)
        })

        fun startManaged(fd: Int, bytes: ByteArray): NativeSession =
            parseStart(NativeCore.nativeStartManaged(fd, kind, json, bytes))
    }

    companion object {
        fun startSsh(fd: Int, request: NativeSessionRequest): NativeSession =
            parseStart(NativeCore.nativeStartSsh(fd, request.toJson()))

        fun startSftp(fd: Int, request: NativeSessionRequest): NativeSession =
            parseStart(NativeCore.nativeStartSftp(fd, request.toJson()))

        fun startHerdr(fd: Int, request: NativeSessionRequest, executable: String, sessionName: String?): NativeSession {
            val json = JSONObject(request.toJson()).put("herdrExecutable", executable)
            sessionName?.let { json.put("herdrSessionName", it) }
            return parseStart(NativeCore.nativeStartHerdr(fd, json.toString()))
        }

        fun prepareSsh(request: NativeSessionRequest) = PreparedStart("ssh", request.toJson())

        fun prepareSftp(request: NativeSessionRequest) = PreparedStart("sftp", request.toJson())

        fun prepareTerminalTransfer(request: NativeSessionRequest, name: String, size: Long): PreparedStart {
            val transfer = JSONObject().put("name", name).put("size", size)
            return PreparedStart("sftp", JSONObject(request.toJson()).put("herdrTuiUpload", transfer).toString())
        }

        fun prepareHerdr(request: NativeSessionRequest, executable: String, sessionName: String?,
            improveTextContrast: Boolean = true, focused: Boolean = true, existingOnly: Boolean = false): PreparedStart {
            val payload = JSONObject(request.toJson()).put("herdrExecutable", executable)
                .put("herdrExistingOnly", existingOnly)
                .put("herdrImproveTextContrast", improveTextContrast).put("herdrFocused", focused)
            sessionName?.let { payload.put("herdrSessionName", it) }
            return PreparedStart("herdr", payload.toString())
        }

        fun prepareHerdrCore(request: NativeSessionRequest, executable: String): PreparedStart {
            val payload = JSONObject(request.toJson()).put("herdrCore", true).put("herdrExecutable", executable)
            return PreparedStart("herdr", payload.toString())
        }

        private fun parseStart(raw: String): NativeSession {
            val response = JSONObject(raw)
            check(response.optBoolean("ok")) {
                response.optString("error", "Unable to start the native session")
            }
            return NativeSession(response.getLong("sessionId"))
        }
    }
}

internal class NativeEvent(raw: String) {
    private val document = JSONObject(raw)

    val type: String = document.getString("type")
    val category: String? = document.optString("category").ifBlank { null }
    val message: String? = document.optString("message").ifBlank { null }
    val fingerprint: String? = document.optString("fingerprint").ifBlank { null }
    val algorithm: String? = document.optString("algorithm").ifBlank { null }
    val expectedFingerprint: String? =
        document.optString("expectedFingerprint").ifBlank { null }
    val exitStatus: Int? = if (document.has("exitStatus")) document.getInt("exitStatus") else null
    val revision: Long? = if (document.has("revision")) document.getLong("revision") else null
    val requestId: String? = document.optString("requestId").ifBlank { null }
    val payload: JSONObject? = document.optJSONObject("payload")
}

internal fun rustCoreBuildInfo(): JSONObject = JSONObject(NativeCore.nativeBuildInfo())

internal fun ghosttyTerminalProbe(): String =
    GhosttySnapshotParser.parse(NativeCore.nativeTerminalProbe()).accessibleText().trim()
