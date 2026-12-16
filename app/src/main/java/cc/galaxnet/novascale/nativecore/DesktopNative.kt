// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.nativecore

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONArray
import org.json.JSONObject

internal data class DesktopDisplay(
    val index: Int, val x: Int, val y: Int, val width: Int, val height: Int, val name: String,
) {
    override fun toString(): String = "DesktopDisplay($index, ${width}x$height)"
}

internal sealed interface DesktopEvent {
    data object Challenge : DesktopEvent
    data object Waiting : DesktopEvent
    data object Ready : DesktopEvent
    data class State(
        val epoch: Long, val display: Int, val displays: List<DesktopDisplay>, val controllable: Boolean,
        val platform: String = "",
    ) : DesktopEvent

    /** One complete compressed MediaCodec access unit, ordered relative to state changes. */
    class Video(
        val epoch: Long, val codec: String, val key: Boolean, val ptsUs: Long, private val packet: ByteArray,
    ) : DesktopEvent {
        val size: Int get() = packet.size - VIDEO_HEADER_BYTES

        /** Keep the JNI array until queueing. Copy its payload directly into the codec's input slot. */
        fun putInto(buffer: ByteBuffer) {
            require(size in 1..buffer.remaining())
            buffer.put(packet, VIDEO_HEADER_BYTES, size)
        }
    }

    data class Failure(val reason: String) : DesktopEvent
}

private const val DESKTOP_API = 1
private const val VIDEO_HEADER_BYTES = 20
private val desktopCodecs = listOf("vp8", "vp9", "h264", "hevc")

/** One transferred stream. The network protocol, permissions and codec state live in Rust. */
internal class DesktopNative private constructor(private val handle: Long) : AutoCloseable {
    private val closed = AtomicBoolean(false)

    val latencyMs: Int?
        get() = if (closed.get()) null else DesktopBridge.nativeLatency(handle).takeIf { it > 0 }

    /** Use one IO worker. Video is a binary snapshot, never a JSON string or a socket read. */
    fun poll(timeoutMs: Int = 500): DesktopEvent? {
        if (closed.get()) return DesktopEvent.Failure("closed")
        return decode(DesktopBridge.nativePoll(handle, timeoutMs.coerceIn(0, 2_000)))
    }

    /** Only accepted once, after a challenge and a fresh route check by the caller. */
    fun login(password: String): Boolean {
        if (closed.get() || password.length > 4096) return false
        val bytes = password.encodeToByteArray(throwOnInvalidSequence = true)
        return try {
            bytes.size <= 4096 && DesktopBridge.nativeLogin(handle, bytes)
        } finally {
            bytes.fill(0)
        }
    }

    private fun send(type: String, epoch: Long, fields: JSONObject.() -> Unit = {}): Boolean {
        if (closed.get() || epoch <= 0L) return false
        val command = JSONObject().put("api", DESKTOP_API).put("type", type).put("epoch", epoch).apply(fields)
        return DesktopBridge.nativeCommand(handle, command.toString())
    }

    /** Acknowledge presentation only from the current Surface, after actual rendering. */
    fun presented(epoch: Long): Boolean = send("presented", epoch)
    fun selectDisplay(epoch: Long, index: Int): Boolean = send("select", epoch) { put("index", index) }
    fun refresh(epoch: Long): Boolean = send("refresh", epoch)
    fun rejectCodec(epoch: Long, codec: String): Boolean =
        codec in desktopCodecs && send("reject", epoch) { put("codec", codec) }

    fun pointer(
        epoch: Long, x: Float, y: Float, action: String, button: Int = 1, dx: Int = 0, dy: Int = 0,
    ): Boolean {
        if (x !in 0f..1f || y !in 0f..1f || action.length > 8) return false
        return send("pointer", epoch) {
            put("x", x.toDouble()).put("y", y.toDouble()).put("action", action)
            put("button", button).put("dx", dx).put("dy", dy)
        }
    }

    fun text(epoch: Long, text: String): Boolean =
        text.isNotEmpty() && text.length <= 65_536 && send("text", epoch) { put("text", text) }

    /** Control, Alt, Shift and Meta use bits 1, 2, 4 and 8 respectively. */
    fun key(epoch: Long, key: String, modifiers: Int = 0): Boolean =
        key.length in 1..16 && send("key", epoch) { put("key", key).put("modifiers", modifiers) }

    override fun close() {
        if (closed.compareAndSet(false, true)) DesktopBridge.nativeClose(handle)
    }

    companion object {
        /** Resolve the library and serialize before the caller gives up ownership of its FD. */
        fun prepare(peer: String, codecs: Set<String>): (Int) -> DesktopNative {
            require(peer.isNotBlank() && peer.length <= 1024 && peer.none(Char::isISOControl))
            require(codecs.isNotEmpty() && codecs.all { it in desktopCodecs })
            val options = JSONObject().put("api", DESKTOP_API).put("peer", peer)
                .put("codecs", JSONArray(codecs)).toString()
            DesktopBridge.load()
            return { fd ->
                val id = DesktopBridge.nativeOpen(fd, options)
                check(id > 0L) { "Desktop stream unavailable" }
                DesktopNative(id)
            }
        }

        internal fun decode(packet: ByteArray): DesktopEvent? {
            if (packet.isEmpty()) return null
            check(packet.size >= 2 && packet[0].toInt() == DESKTOP_API)
            return when (packet[1].toInt()) {
                1 -> DesktopEvent.Challenge
                2 -> DesktopEvent.Waiting
                3 -> DesktopEvent.Ready
                4 -> {
                    val state = JSONObject(packet.decodeToString(2))
                    val displays = state.getJSONArray("displays")
                    val rows = List(displays.length()) { i ->
                        val item = displays.getJSONObject(i)
                        DesktopDisplay(i, item.getInt("x"), item.getInt("y"),
                            item.getInt("width"), item.getInt("height"), item.getString("name"))
                    }
                    val platform = when (val value = state.optString("platform")) {
                        "Windows", "Linux", "macOS", "iOS", "Android" -> value
                        else -> ""
                    }
                    DesktopEvent.State(state.getLong("epoch"), state.getInt("display"), rows,
                        state.getBoolean("controllable"), platform)
                }
                5 -> {
                    check(packet.size > VIDEO_HEADER_BYTES)
                    val codec = packet[2].toInt()
                    check(codec in desktopCodecs.indices && packet[3].toInt() in 0..1)
                    val data = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
                    val epoch = data.getLong(4)
                    val ptsUs = data.getLong(12)
                    check(epoch > 0 && ptsUs > 0)
                    DesktopEvent.Video(epoch, desktopCodecs[codec], packet[3].toInt() == 1, ptsUs, packet)
                }
                6 -> DesktopEvent.Failure(packet.decodeToString(2))
                else -> error("Unknown desktop event")
            }
        }
    }
}

private object DesktopBridge {
    init { System.loadLibrary("nova_core") }
    fun load() = Unit
    @JvmStatic external fun nativeOpen(fd: Int, options: String): Long
    @JvmStatic external fun nativeLogin(handle: Long, password: ByteArray): Boolean
    @JvmStatic external fun nativeCommand(handle: Long, command: String): Boolean
    @JvmStatic external fun nativePoll(handle: Long, timeoutMs: Int): ByteArray
    @JvmStatic external fun nativeLatency(handle: Long): Int
    @JvmStatic external fun nativeClose(handle: Long)
}
