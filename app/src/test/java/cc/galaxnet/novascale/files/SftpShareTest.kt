// Copyright (C) 2026 NovaScale contributors. SPDX-License-Identifier: Apache-2.0
package cc.galaxnet.novascale.files

import cc.galaxnet.novascale.R
import cc.galaxnet.novascale.remote.RemoteConnectionConfig
import cc.galaxnet.novascale.remote.SshSecurity
import cc.galaxnet.novascale.remote.SshTransport
import org.junit.Assert.*
import org.junit.Test

class SftpShareTest {
    private val config = RemoteConnectionConfig(host = "server", username = "alex", tailnetProfileId = "profile")
    private val listing = SftpConnectionState(
        connected = true, currentPath = "/home/alex", canonicalPath = "/home/alex",
        security = SshSecurity(35, hostFingerprint = "SHA256:fixture"),
    )

    @Test
    fun favoriteBindsTheExactHostAccountRouteAndProfile() {
        val folder = checkNotNull(listing.reviewedFolder("peer", config))
        assertFalse(folder.traditional)
        assertTrue(folder.matches("peer", config))
        assertFalse(folder.matches("peer", config.copy(username = "other")))
        assertFalse(folder.matches("peer", config.copy(host = "other")))
        assertFalse(folder.matches("peer", config.copy(port = "2022")))
        assertFalse(folder.matches("other", config))
        assertFalse(folder.matches("peer", config.copy(tailnetProfileId = "second")))
        assertFalse(folder.matches("peer", config.copy(transport = SshTransport.DIRECT)))
        assertFalse(folder.toString().contains("alex"))

        val id = "traditional:fixture"
        val routed = checkNotNull(listing.reviewedFolder(id, config))
        assertTrue(routed.traditional)
        assertFalse(routed.matches(id, config.copy(tailnetProfileId = "second")))
        val direct = config.copy(transport = SshTransport.DIRECT, tailnetProfileId = null)
        assertFalse(routed.matches(id, direct))
        val global = checkNotNull(listing.reviewedFolder(id, direct))
        assertTrue(global.matches(id, direct))
        assertFalse(global.matches(id, config))
        assertNull(global.profileId)
    }

    @Test
    fun missingChangedOrUnverifiedFoldersCannotBeSelected() {
        assertNull(listing.reviewedFolder("", config))
        assertNull(listing.reviewedFolder("peer", config.copy(tailnetProfileId = null)))
        assertNull(listing.copy(connected = false).reviewedFolder("peer", config))
        assertNull(listing.copy(busy = true).reviewedFolder("peer", config))
        assertNull(listing.copy(security = null).reviewedFolder("peer", config))
        assertNull(listing.copy(canonicalPath = null).reviewedFolder("peer", config))
        assertNull(listing.copy(canonicalPath = "/bad/../target").reviewedFolder("peer", config))
        assertNull(listing.copy(currentPath = "link").reviewedFolder("peer", config))
    }

    @Test
    fun reviewBindsBothTheAliasAndItsResolvedDirectory() {
        val downloads = listing.copy(currentPath = "/Users/alex/Downloads", canonicalPath = "/Volumes/Data/Downloads")
        val selected = checkNotNull(downloads.reviewedFolder("peer", config))
        assertEquals("/Users/alex/Downloads", selected.path)
        assertEquals("/Volumes/Data/Downloads", selected.resolvedPath)
        assertNotEquals(selected, downloads.copy(canonicalPath = "/Volumes/Other").reviewedFolder("peer", config))
        assertNotEquals(selected, downloads.copy(currentPath = selected.resolvedPath).reviewedFolder("peer", config))
    }

    @Test
    fun malformedNamesAndOccupiedLinksAreRejectedBeforeDispatch() {
        assertTrue(validShareDirectory("/"))
        assertTrue(validShareDirectory("/home/用户/Sample files"))
        val entries = listOf(SftpEntry("file", "/file", "symlink", null, null, null))
        assertEquals(R.string.sftp_share_exists, sharedNameError("/", "file", entries))
        assertNull(sharedNameError("/", "a file's name.png", entries))
        for (name in listOf(" ", ".", "..", "a/b", "a\\b", "a\u202Eb", "a\nb", "a ".repeat(130), "界".repeat(86))) {
            if (name != "a/b") assertFalse(validShareDirectory("/home/$name"))
            assertEquals(R.string.sftp_share_invalid_name, sharedNameError("/", name, entries))
        }
        assertFalse(validShareDirectory("/a/b/../c"))
        assertFalse(validShareDirectory("//network"))
        assertFalse(validShareDirectory("relative"))
    }
}
