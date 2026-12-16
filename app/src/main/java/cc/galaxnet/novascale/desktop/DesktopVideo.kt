// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.desktop

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Surface
import cc.galaxnet.novascale.nativecore.DesktopDisplay
import cc.galaxnet.novascale.nativecore.DesktopEvent

internal val desktopMimeTypes = mapOf(
    "vp8" to MediaFormat.MIMETYPE_VIDEO_VP8,
    "vp9" to MediaFormat.MIMETYPE_VIDEO_VP9,
    "h264" to MediaFormat.MIMETYPE_VIDEO_AVC,
    "hevc" to MediaFormat.MIMETYPE_VIDEO_HEVC,
)

internal fun desktopCodecs(): Set<String> {
    val decoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filterNot { it.isEncoder }
    return desktopMimeTypes.filterValues { mime -> decoders.any { info ->
        info.supportedTypes.any { it.equals(mime, true) } && runCatching {
            val caps = info.getCapabilitiesForType(mime)
            caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface) ||
                caps.videoCapabilities != null
        }.getOrDefault(false)
    } }.keys
}

/** Single IO owner. Compressed frames go directly into MediaCodec. No decoded bitmaps enter Compose. */
internal class DesktopVideo(
    val surface: Surface,
    val epoch: Long,
    val codecName: String,
    display: DesktopDisplay,
    private val onRendered: (DesktopVideo) -> Unit,
) : AutoCloseable {
    private val info = MediaCodec.BufferInfo()
    private val decoder: MediaCodec
    @Volatile private var closed = false
    @Volatile private var confirmed = false
    @Volatile private var pending: RenderStamp? = null
    private var texturePts: Long? = null

    private class RenderStamp(val timeNs: Long, val ptsUs: Long)

    // Before Android 14 even a rendered frame may never be reported by
    // MediaCodec. A static monitor can have exactly one frame. Only accept
    // an actual TextureView update matching a buffer from this decoder.
    fun textureUpdated(timeNs: Long) {
        val stamp = pending ?: return
        if (confirmed || closed || timeNs != stamp.timeNs || !surface.isValid) return
        confirmed = true
        pending = null
        texturePts = stamp.ptsUs
        onRendered(this)
    }

    init {
        val mime = desktopMimeTypes.getValue(codecName)
        require(display.width in 1..8192 && display.height in 1..8192 &&
            display.width.toLong() * display.height <= 16_777_216L)
        val format = MediaFormat.createVideoFormat(mime, display.width, display.height).apply {
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 * 1024 * 1024)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
        }
        val selected = MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format)
        decoder = if (selected == null) MediaCodec.createDecoderByType(mime) else MediaCodec.createByCodecName(selected)
        try {
            if (Build.VERSION.SDK_INT >= 30 && runCatching {
                    decoder.codecInfo.getCapabilitiesForType(mime)
                        .isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)
                }.getOrDefault(false)) {
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            decoder.configure(format, surface, null, 0)
            decoder.setOnFrameRenderedListener({ _, ptsUs, _ ->
                // Both callbacks run on main. Count the same frame only once.
                if (!closed && surface.isValid && ptsUs != texturePts) {
                    confirmed = true
                    pending = null
                    onRendered(this)
                }
            }, Handler(Looper.getMainLooper()))
            decoder.start()
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    fun queue(video: DesktopEvent.Video): Boolean {
        require(video.epoch == epoch && video.codec == codecName)
        drain()
        // A newly started software decoder can take more than one frame
        // interval to offer its first slot. Keep the sole keyframe while it starts.
        val slot = decoder.dequeueInputBuffer(if (video.key && !confirmed) 250_000L else 15_000L)
        if (slot < 0) return false
        val buffer = checkNotNull(decoder.getInputBuffer(slot))
        buffer.clear()
        video.putInto(buffer)
        decoder.queueInputBuffer(slot, 0, video.size, video.ptsUs,
            if (video.key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
        drain()
        return true
    }

    fun drain() {
        repeat(12) {
            val index = decoder.dequeueOutputBuffer(info, 0)
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return
            if (index >= 0) {
                val render = info.size > 0 && surface.isValid
                if (render && !confirmed && Build.VERSION.SDK_INT < 34) {
                    val stamp = RenderStamp(System.nanoTime(), info.presentationTimeUs)
                    pending = stamp
                    decoder.releaseOutputBuffer(index, stamp.timeNs)
                } else decoder.releaseOutputBuffer(index, render)
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { decoder.release() }
    }
}
