// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.sharing

import android.content.Intent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class IncomingShareTest {
    @Test fun permissionAndMetadataRunOffTheCallerThreadInOrder() = runBlocking {
        val caller = Thread.currentThread()
        var granted = false
        val name = readGrantedShare(checkRead = {
            assertNotSame(caller, Thread.currentThread())
            granted = true
            true
        }) {
            assertTrue(granted)
            assertNotSame(caller, Thread.currentThread())
            "photo.png"
        }
        assertEquals("photo.png", name)
        assertNull(readGrantedShare<String>({ false }) { error("Read after permission denial") })
    }

    @Test fun cancellationDuringLiveCheckPreventsMetadataQuery() = runBlocking {
        val checking = CompletableDeferred<Unit>()
        val unblock = CountDownLatch(1)
        var queried = false
        val job = launch {
            readGrantedShare(checkRead = {
                checking.complete(Unit)
                check(unblock.await(5, TimeUnit.SECONDS))
                true
            }) { queried = true }
        }
        try {
            withTimeout(5_000) { checking.await() }
            job.cancel()
        } finally {
            unblock.countDown()
        }
        job.join()
        assertFalse(queried)
    }

    @Test fun oneStreamEvenIfAndroidMirrorsItIntoTheClip() {
        assertNull(singleAttachment<String>(null, null))
        assertNull(singleAttachment("first", "another"))
        assertEquals("one", singleAttachment("one", null))
        assertEquals("one", singleAttachment(null, "one"))
        assertEquals("one", singleAttachment("one", "one"))
    }

    @Test fun doNotAccessOwnProvidersOrAnAmbiguousAuthority() {
        val app = "test.package"
        for (host in listOf("", " ", app, "TEST.package.files", "10@test.package.files", "10@other", "other/path")) {
            assertFalse(host, externalAuthority(host, app))
        }
        assertTrue(externalAuthority("other.files", app))
    }

    @Test fun onlyAnExactMediaStoreReadClipCanRecoverFromACallerCheckFailure() {
        val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
        assertTrue(isMediaReadClip("media", true, read))
        assertFalse(isMediaReadClip("media", false, read))
        assertFalse(isMediaReadClip("media", true, 0))
        assertFalse(isMediaReadClip("media", true, Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
        assertFalse(isMediaReadClip("media", true, read or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION))
        for (authority in listOf(null, "media.other", "other.media", "10@media", "media@other", "m%65dia")) {
            assertFalse(isMediaReadClip(authority, true, read))
        }
    }

    @Test fun onlySafeLeafNamesReachTheReview() {
        for (name in listOf(null, "", "..", "/tmp/b", "../file", "a\\b", "f\r\n", "over\u202eride", "界".repeat(86))) {
            assertEquals("attachment.png", shareLeafName(name, "png"))
        }
        assertEquals("attachment.bin", shareLeafName(null, "../pdf"))
        assertEquals("a's file.照片", shareLeafName("a's file.照片", "txt"))
    }
}
