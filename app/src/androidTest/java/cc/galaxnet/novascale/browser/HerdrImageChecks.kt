/* Copyright (C) 2026 NovaScale contributors. SPDX-License-Identifier: Apache-2.0 */
package cc.galaxnet.novascale.browser

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import cc.galaxnet.novascale.terminalfeature.upload.CORE_AND_IMAGE_LIMIT
import cc.galaxnet.novascale.terminalfeature.upload.InvalidClipboardImage
import cc.galaxnet.novascale.terminalfeature.upload.UploadTooLarge
import cc.galaxnet.novascale.terminalfeature.upload.prepareClipboardImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CancellationException
import kotlin.random.Random

internal object HerdrImageChecks {
    fun run() {
        val png = fixture(4, 2) { it.setPixel(1, 0, Color.RED) }
        roundTrip(png) {
            check(it.width == 4 && it.height == 2)
            check(it.getPixel(1, 0) == Color.RED && it.getPixel(0, 0) == Color.TRANSPARENT)
        }
        val jpeg = fixture(4, 2, Bitmap.CompressFormat.JPEG) { it.eraseColor(Color.BLUE) }
        // JPEG APP1 segment containing just the EXIF orientation tag (6 = 90° clockwise).
        val rotation = byteArrayOf(
            -1, -31, 0, 34, 69, 120, 105, 102, 0, 0, 77, 77, 0, 42, 0, 0, 0, 8,
            0, 1, 1, 18, 0, 3, 0, 0, 0, 1, 0, 6, 0, 0, 0, 0, 0, 0,
        )
        roundTrip(jpeg.copyOf(2) + rotation + jpeg.copyOfRange(2, jpeg.size)) {
            check(it.width == 2 && it.height == 4)
        }
        // A synthetic camera photo exceeds the full-size bitmap budget but fits as JPEG.
        val photo = fixture(4500, 3000, Bitmap.CompressFormat.JPEG, Bitmap.Config.RGB_565) {
            it.eraseColor(Color.BLUE)
        }
        roundTrip(photo.copyOf(2) + rotation + photo.copyOfRange(2, photo.size)) {
            check(it.width * it.height in 1_990_000..2_000_000)
            check(kotlin.math.abs(3 * it.width - 2 * it.height) <= 3)
        }
        // Preserve a compressible screenshot even when it exceeds the fallback pixel budget.
        roundTrip(fixture(2000, 1200)) {
            check(it.width == 2000 && it.height == 1200 && it.getPixel(0, 0) == Color.TRANSPARENT)
        }
        for (invalid in listOf(byteArrayOf(), "text".toByteArray(), png.copyOf(24), fixture(8193, 1))) {
            expect<InvalidClipboardImage> {
                prepareClipboardImage(invalid.inputStream(), Counter(), ::unexpectedReset) {}
            }
        }
        expect<UploadTooLarge> {
            // Include a valid image prefix to catch decoders that ignore oversized trailing data.
            val input = png.copyOf(CORE_AND_IMAGE_LIMIT + 1).inputStream()
            prepareClipboardImage(input, Counter(), ::unexpectedReset) {}
        }
        cancellationAndErrors(png)
        expandedPngLimit()
    }

    private fun cancellationAndErrors(png: ByteArray) {
        val input = png.inputStream()
        val output = Counter()
        expect<CancellationException> {
            prepareClipboardImage(input, output, ::unexpectedReset) {
                if (input.available() < png.size) throw CancellationException()
            }
        }
        check(output.count == 0)
        expect<CancellationException> {
            prepareClipboardImage(png.inputStream(), output, ::unexpectedReset) {
                if (output.count > 0) throw CancellationException()
            }
        }
        val broken = object : OutputStream() {
            override fun write(value: Int) = throw IOException()
        }
        expect<IOException> { prepareClipboardImage(png.inputStream(), broken, ::unexpectedReset) {} }
    }

    private fun expandedPngLimit() {
        // Noise fits the transfer as JPEG but exceeds the same cap once converted to PNG.
        val jpeg = fixture(2048, 2048, Bitmap.CompressFormat.JPEG) { bitmap ->
            val random = Random(42)
            val row = IntArray(bitmap.width)
            repeat(bitmap.height) { y ->
                for (x in row.indices) row[x] = random.nextInt() or Color.BLACK
                bitmap.setPixels(row, 0, row.size, 0, y, row.size, 1)
            }
        }
        check(jpeg.size < CORE_AND_IMAGE_LIMIT)
        // Match the unlinked staging file used by both Herdr transports. A partial
        // full-size PNG must be discarded before writing the smaller replacement.
        val file = File.createTempFile("herdr-image-", ".png")
        try {
            file.inputStream().use { reader ->
                file.outputStream().use { sink ->
                    check(file.delete())
                    var resets = 0
                    val size = prepareClipboardImage(jpeg.inputStream(), sink, {
                        check(++resets == 1 && sink.channel.size() in 1L..CORE_AND_IMAGE_LIMIT.toLong())
                        sink.channel.truncate(0L)
                    }) {}
                    check(resets == 1 && size in 1L..CORE_AND_IMAGE_LIMIT.toLong() && sink.channel.size() == size)
                }
                val bitmap = checkNotNull(BitmapFactory.decodeStream(reader))
                try {
                    check(bitmap.width == bitmap.height && bitmap.width * bitmap.height in 1_990_000..2_000_000)
                } finally {
                    bitmap.recycle()
                }
            }
        } finally {
            file.delete()
        }
    }

    private fun unexpectedReset(): Unit = error("Unexpected image resize after staging")

    private fun fixture(
        width: Int,
        height: Int,
        format: Bitmap.CompressFormat = Bitmap.CompressFormat.PNG,
        config: Bitmap.Config = Bitmap.Config.ARGB_8888,
        draw: (Bitmap) -> Unit = {},
    ): ByteArray {
        val bitmap = Bitmap.createBitmap(width, height, config)
        try {
            draw(bitmap)
            val bytes = ByteArrayOutputStream()
            check(bitmap.compress(format, 90, bytes))
            return bytes.toByteArray()
        } finally {
            bitmap.recycle()
        }
    }

    private fun roundTrip(input: ByteArray, verify: (Bitmap) -> Unit) {
        val output = ByteArrayOutputStream()
        val size = prepareClipboardImage(input.inputStream(), output, ::unexpectedReset) {}
        val bytes = output.toByteArray()
        check(size == bytes.size.toLong() && size in 1L..CORE_AND_IMAGE_LIMIT.toLong())
        check(bytes.copyOf(8).contentEquals(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)))
        val bitmap = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        try {
            verify(bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    private class Counter : OutputStream() {
        var count = 0
        override fun write(value: Int) { ++count }
        override fun write(buffer: ByteArray, offset: Int, length: Int) { count += length }
    }

    private inline fun <reified T : Exception> expect(block: () -> Unit) {
        val failure = runCatching(block).exceptionOrNull()
        check(failure is T) { "Expected ${T::class.java.simpleName}, received ${failure?.javaClass?.simpleName}" }
    }
}
