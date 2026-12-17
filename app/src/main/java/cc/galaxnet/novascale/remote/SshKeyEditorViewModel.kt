// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.remote

import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cc.galaxnet.novascale.R
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/** Even an unknown-length provider must reach EOF. Never parse a truncated prefix. */
internal fun readSshKeyInput(stream: InputStream, buffer: ByteArray): Int {
    require(buffer.size == SSH_KEY_LIMIT + 1)
    var count = 0
    while (count <= SSH_KEY_LIMIT) {
        val read = stream.read(buffer, count, buffer.size - count)
        if (read < 0) return count
        if (read == 0) throw IOException()
        count += read
    }
    throw SshKeyImportException("too_large")
}

private suspend fun readKeyDocument(context: Context, uri: Uri): ByteArray {
    if (uri.scheme != "content") throw IOException()
    val buffer = ByteArray(SSH_KEY_LIMIT + 1)
    try {
        val size = withContext(Dispatchers.IO) {
            suspendCancellableCoroutine<Int> { continuation ->
                val signal = CancellationSignal()
                val reader = AtomicReference<InputStream?>()
                continuation.invokeOnCancellation {
                    // The provider may be serving an open-ended pipe. Never close a remote stream on Main.
                    Dispatchers.IO.dispatch(EmptyCoroutineContext) {
                        runCatching { signal.cancel() }
                        runCatching { reader.get()?.close() }
                    }
                }
                try {
                    val asset = context.contentResolver.openAssetFileDescriptor(uri, "r", signal) ?: throw IOException()
                    val bytes = asset.use {
                        it.createInputStream().use { stream ->
                            reader.set(stream)
                            continuation.context.ensureActive()
                            readSshKeyInput(stream, buffer)
                        }
                    }
                    continuation.resume(bytes)
                } catch (failure: Exception) {
                    continuation.resumeWithException(failure)
                } finally {
                    reader.set(null)
                }
            }
        }
        return buffer.copyOf(size)
    } finally {
        buffer.fill(0)
    }
}

private fun keyBytes(text: CharSequence): ByteArray {
    if (text.length > SSH_KEY_LIMIT) throw SshKeyImportException("too_large")
    val bytes = text.toString().encodeToByteArray()
    if (bytes.size <= SSH_KEY_LIMIT) return bytes
    bytes.fill(0)
    throw SshKeyImportException("too_large")
}

internal data class SshKeyEditorState(
    val reading: Boolean = false,
    val locked: Boolean = false,
    val encrypted: Boolean = false,
    val algorithm: String? = null,
    val fingerprint: String? = null,
    val duplicate: SshKeyInfo? = null,
    val saving: Boolean = false,
    val savedKey: SshKeyInfo? = null,
    @StringRes val error: Int? = null,
)

/** Scoped to the open sheet. Only public fields may reach Compose or survive a configuration change. */
internal class SshKeyEditorViewModel(private val repository: SshKeyRepository) : ViewModel() {
    private val mutableState = MutableStateFlow(SshKeyEditorState())
    val state = mutableState.asStateFlow()
    private var encryptedInput: ByteArray? = null
    private var preview: SshKeyPreview? = null

    fun openDocument(context: Context, uri: Uri) = inspect { readKeyDocument(context.applicationContext, uri) }

    /** User action only. Never follow URIs, intents or coercions supplied by a clipboard provider. */
    fun paste(context: Context) = inspect {
        val clip = context.getSystemService(ClipboardManager::class.java).primaryClip
        val text = clip?.takeIf { it.itemCount == 1 }?.getItemAt(0)?.text
        if (text.isNullOrBlank()) throw SshKeyImportException("empty_clipboard")
        keyBytes(text)
    }

    fun fromHost(config: RemoteConnectionConfig) = inspect(config.passphrase) { keyBytes(config.privateKey) }

    fun unlock(passphrase: String) = inspect(passphrase) {
        checkNotNull(encryptedInput).also { encryptedInput = null }
    }

    fun readFailed() {
        mutableState.value = mutableState.value.copy(error = R.string.ssh_key_read_error)
    }

    private fun inspect(passphrase: String = "", read: suspend () -> ByteArray) {
        val current = mutableState.value
        if (current.reading || current.saving || current.savedKey != null) return
        preview?.close()
        preview = null
        mutableState.value = SshKeyEditorState(reading = true)
        viewModelScope.launch {
            var input: ByteArray? = null
            var secret: ByteArray? = null
            try {
                input = read()
                if (input.isEmpty()) throw SshKeyImportException("invalid")
                secret = keyBytes(passphrase)
                val result = repository.inspect(input, secret)
                preview = result
                mutableState.value = SshKeyEditorState(
                    algorithm = result.algorithm,
                    fingerprint = result.fingerprint,
                    encrypted = passphrase.isNotEmpty(),
                    duplicate = result.existing,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: SshKeyImportException) {
                // Dismissing a sheet can race a failed native parse. Leave its input to the wipe below.
                ensureActive()
                val locked = failure.status == "encrypted" || failure.status == "wrong_passphrase"
                if (locked) {
                    encryptedInput?.fill(0)
                    encryptedInput = input
                    input = null
                }
                mutableState.value = SshKeyEditorState(locked = locked, error = when (failure.status) {
                    "encrypted" -> null
                    "wrong_passphrase" -> R.string.ssh_key_wrong_passphrase
                    "unsupported" -> R.string.ssh_key_unsupported
                    "too_expensive" -> R.string.ssh_key_expensive
                    "too_large" -> R.string.ssh_key_too_large
                    "empty_clipboard" -> R.string.ssh_key_empty_clipboard
                    else -> R.string.ssh_key_invalid
                })
            } catch (_: Exception) {
                mutableState.value = SshKeyEditorState(error = if (input == null) R.string.ssh_key_read_error
                    else R.string.ssh_key_storage_error)
            } finally {
                input?.fill(0)
                secret?.fill(0)
                if (!mutableState.value.locked) {
                    encryptedInput?.fill(0)
                    encryptedInput = null
                }
            }
        }
    }

    fun save(label: String, generate: String?) {
        val current = mutableState.value
        if (current.saving || current.reading || current.savedKey != null) return
        val imported = preview
        if (generate == null && imported == null) return
        mutableState.value = current.copy(saving = true, error = null)
        viewModelScope.launch {
            try {
                val saved = if (generate != null) repository.generate(label.trim(), generate)
                    else repository.save(current.duplicate?.label ?: label.trim(), checkNotNull(imported))
                mutableState.value = SshKeyEditorState(savedKey = saved)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                mutableState.value = SshKeyEditorState(error = R.string.ssh_key_save_error)
            } finally {
                imported?.close()
                preview = null
            }
        }
    }

    override fun onCleared() {
        encryptedInput?.fill(0)
        if (!mutableState.value.saving) preview?.close()
    }
}
