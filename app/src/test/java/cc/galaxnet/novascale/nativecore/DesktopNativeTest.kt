// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.nativecore

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopNativeTest {
    private fun picture(codec: Int, key: Int, epoch: Long = 17L): ByteArray =
        ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .put(byteArrayOf(1, 5, codec.toByte(), key.toByte()))
            .putLong(epoch).putLong(123_450).put(byteArrayOf(0, 1, -1, 2)).array()

    @Test fun putsOnlyAccessUnitBytesIntoCodecSlot() {
        for ((tag, name) in listOf("vp8", "vp9", "h264", "hevc").withIndex()) {
            val frame = DesktopNative.decode(picture(tag, 1)) as DesktopEvent.Video
            assertEquals(name, frame.codec)
            assertEquals(17L, frame.epoch)
            assertEquals(123_450L, frame.ptsUs)
            assertEquals(4, frame.size)
            assertTrue(frame.key)
            val slot = ByteBuffer.allocateDirect(4)
            frame.putInto(slot)
            assertEquals(0, slot.remaining())
            slot.flip()
            val bytes = ByteArray(4)
            slot.get(bytes)
            assertArrayEquals(byteArrayOf(0, 1, -1, 2), bytes)
            assertTrue(runCatching { frame.putInto(ByteBuffer.allocate(3)) }.isFailure)
        }
        assertFalse((DesktopNative.decode(picture(0, 0)) as DesktopEvent.Video).key)
    }

    @Test fun rejectsMalformedHeadersAndEmptyAccessUnits() {
        val packet = picture(0, 1)
        val invalid = listOf(
            byteArrayOf(1), byteArrayOf(2, 1), byteArrayOf(1, 7),
            packet.copyOf(19), packet.copyOf(20), picture(4, 1), picture(0, 2), picture(0, 1, 0),
        )
        for (raw in invalid) assertTrue(runCatching { DesktopNative.decode(raw) }.isFailure)
    }

    @Test fun decodesPermissionsAndMonitorGeometryWithoutLoggingPeerNames() {
        val body = """{"epoch":2,"display":0,"controllable":false,"displays":[
            {"width":1280,"height":720,"x":-1280,"y":0,"name":"host data"}]}"""
        val state = DesktopNative.decode(byteArrayOf(1, 4) + body.encodeToByteArray()) as DesktopEvent.State
        assertEquals(2L, state.epoch)
        assertEquals(-1280, state.displays.single().x)
        assertFalse(state.controllable)
        assertEquals("", state.platform)
        assertFalse("host data" in state.toString())
        assertNull(DesktopNative.decode(byteArrayOf()))
        assertEquals(DesktopEvent.Challenge, DesktopNative.decode(byteArrayOf(1, 1)))
        assertEquals(DesktopEvent.Waiting, DesktopNative.decode(byteArrayOf(1, 2)))
        assertEquals(DesktopEvent.Ready, DesktopNative.decode(byteArrayOf(1, 3)))
        assertEquals(DesktopEvent.Failure("password"),
            DesktopNative.decode(byteArrayOf(1, 6) + "password".encodeToByteArray()))
    }

    @Test fun platformHintSurvivesDisplayChangesWithoutForwardingHostText() {
        fun read(platform: String): DesktopEvent.State {
            val body = """{"epoch":3,"display":1,"controllable":true,"platform":"$platform","displays":[
                {"width":640,"height":480,"x":0,"y":0,"name":""},
                {"width":1280,"height":720,"x":-1280,"y":0,"name":""}]}"""
            return DesktopNative.decode(byteArrayOf(1, 4) + body.encodeToByteArray()) as DesktopEvent.State
        }
        for (platform in listOf("macOS", "Linux", "Windows", "Android", "iOS")) {
            val state = read(platform)
            assertEquals(platform, state.platform)
            assertEquals(-1280, state.displays[state.display].x)
        }
        assertEquals("", read("private host data").platform)
        assertFalse("private host data" in read("private host data").toString())
    }
}
