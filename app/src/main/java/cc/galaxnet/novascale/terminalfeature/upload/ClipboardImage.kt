/*
 * NovaScale for Android
 * Copyright (C) 2026 NovaScale contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package cc.galaxnet.novascale.terminalfeature.upload

import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.util.Size
import androidx.core.graphics.scale
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import kotlin.math.sqrt

internal class InvalidClipboardImage : Exception()

private const val MAX_IMAGE_SIDE = 8192
private const val MAX_SOURCE_PIXELS = 32L * 1024 * 1024
private const val MAX_FULL_SIZE_PIXELS = 8L * 1024 * 1024
// Leave room below 8 MiB even for four bytes per pixel plus PNG framing.
private const val REDUCED_PIXELS = 2_000_000L

/** Both streams belong to the upload worker. [resetDestination] truncates and rewinds its staging file. */
internal fun prepareClipboardImage(
    source: InputStream,
    destination: OutputStream,
    resetDestination: () -> Unit,
    checkActive: () -> Unit,
): Long {
    val bitmap = decodeClipboardImage(source, checkActive)
    try {
        return encodePng(bitmap, destination, checkActive)
    } catch (overflow: UploadTooLarge) {
        // A JPEG can fit the input limit but expand beyond it as PNG. Retry locally once,
        // before handing anything to the network, without reopening the clipboard URI.
        checkActive()
        if (bitmap.width.toLong() * bitmap.height <= REDUCED_PIXELS) throw overflow
        resetDestination()
        val size = reducedSize(bitmap.width, bitmap.height)
        val scaled = bitmap.scale(size.width, size.height, filter = true)
        try {
            return encodePng(scaled, destination, checkActive)
        } finally {
            scaled.recycle()
        }
    } finally {
        bitmap.recycle()
    }
}

private fun reducedSize(width: Int, height: Int): Size {
    val scale = sqrt(REDUCED_PIXELS.toDouble() / (width.toLong() * height))
    return Size((width * scale).toInt().coerceAtLeast(1), (height * scale).toInt().coerceAtLeast(1))
}

private fun encodePng(bitmap: Bitmap, destination: OutputStream, checkActive: () -> Unit): Long {
    checkActive()
    val output = PngOutput(destination, checkActive)
    val success = bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
    output.failure?.let { throw it }
    checkActive()
    if (!success || output.count == 0L) throw InvalidClipboardImage()
    return output.count
}

private fun decodeClipboardImage(source: InputStream, checkActive: () -> Unit): Bitmap {
    // Read through EOF even if a decoder would stop earlier. Expose just the populated
    // part of the buffer without making another full-sized copy via toByteArray().
    val encoded = object : ByteArrayOutputStream(64 * 1024) {
        fun imageSource() = ImageDecoder.createSource(ByteBuffer.wrap(buf, 0, count))
    }
    if (stageCoreDocument(source, encoded, checkActive) == 0L) throw InvalidClipboardImage()
    checkActive()
    return try {
        // ImageDecoder applies EXIF orientation and rejects partial images by default.
        ImageDecoder.decodeBitmap(encoded.imageSource()) { decoder, info, _ ->
            checkActive()
            val size = info.size
            val pixels = size.width.toLong() * size.height
            if (size.width !in 1..MAX_IMAGE_SIDE || size.height !in 1..MAX_IMAGE_SIDE ||
                pixels > MAX_SOURCE_PIXELS
            ) throw InvalidClipboardImage()
            if (pixels > MAX_FULL_SIZE_PIXELS) {
                val reduced = reducedSize(size.width, size.height)
                decoder.setTargetSize(reduced.width, reduced.height)
            }
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
        }
    } catch (_: IOException) {
        throw InvalidClipboardImage()
    } catch (_: IllegalArgumentException) {
        throw InvalidClipboardImage()
    }
}

/** Native bitmap compression can swallow stream exceptions. Keep the first failure and
 * stop writing immediately, then propagate it on the Kotlin side of the call. */
private class PngOutput(
    private val destination: OutputStream,
    private val checkActive: () -> Unit,
) : OutputStream() {
    var count = 0L
        private set
    var failure: Exception? = null
        private set

    override fun write(value: Int) = write(byteArrayOf(value.toByte()))

    override fun write(buffer: ByteArray, offset: Int, length: Int) {
        if (failure != null) return
        try {
            checkActive()
            if (count + length > CORE_AND_IMAGE_LIMIT) throw UploadTooLarge()
            destination.write(buffer, offset, length)
            count += length
        } catch (e: Exception) {
            failure = e
        }
    }
}
