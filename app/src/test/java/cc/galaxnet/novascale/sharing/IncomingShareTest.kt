// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.sharing

import android.content.Intent
import org.junit.Assert.*
import org.junit.Test

class IncomingShareTest {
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
