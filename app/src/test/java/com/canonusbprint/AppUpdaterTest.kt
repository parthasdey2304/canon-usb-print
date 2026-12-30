package com.canonusbprint

import com.canonusbprint.update.UpdateVersionHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {

    @Test
    fun comparesSemanticVersionsCorrectly() {
        assertTrue(UpdateVersionHelper.isNewerVersion("v2.2.0", "2.1.0"))
        assertTrue(UpdateVersionHelper.isNewerVersion("v2.10.0", "2.2.0"))
        assertTrue(UpdateVersionHelper.isNewerVersion("3.0", "2.9.9"))
        assertFalse(UpdateVersionHelper.isNewerVersion("v2.1.0", "2.1.0"))
        assertFalse(UpdateVersionHelper.isNewerVersion("1.9.9", "2.0.0"))
        assertEquals(0, UpdateVersionHelper.compareVersions("v2.2.0-beta", "2.2.0"))
    }

    @Test
    fun parsesGitHubReleaseJsonAndPrefersCanonApkAsset() {
        val sha = "8A2BA245A5B539A8B38070BD169C57863AD4C1F1A163D8AF0312BA4780DBD043"
        val json = """
            {
              "tag_name": "v2.3.0",
              "name": "Canon USB Print v2.3.0",
              "html_url": "https://github.com/parthasdey2304/canon-usb-print/releases/tag/v2.3.0",
              "body": "Line 1\n- **SHA-256:** `$sha`\nLine 3",
              "assets": [
                {
                  "name": "notes.txt",
                  "size": 120,
                  "browser_download_url": "https://example.com/notes.txt",
                  "url": "https://api.github.com/repos/a/b/releases/assets/1"
                },
                {
                  "name": "CanonUsbPrint.apk",
                  "size": 2350000,
                  "browser_download_url": "https://github.com/parthasdey2304/canon-usb-print/releases/download/v2.3.0/CanonUsbPrint.apk",
                  "url": "https://api.github.com/repos/parthasdey2304/canon-usb-print/releases/assets/2"
                }
              ]
            }
        """.trimIndent()

        val parsed = UpdateVersionHelper.parseReleaseJson(json)
        assertEquals("v2.3.0", parsed.tagName)
        assertEquals("2.3.0", parsed.normalizedVersion)
        assertEquals("Canon USB Print v2.3.0", parsed.title)
        assertEquals(sha, parsed.expectedSha256)
        assertNotNull(parsed.apkAsset)
        assertEquals("CanonUsbPrint.apk", parsed.apkAsset!!.name)
        assertEquals(2350000L, parsed.apkAsset!!.sizeBytes)
        assertEquals(
            "https://api.github.com/repos/parthasdey2304/canon-usb-print/releases/assets/2",
            parsed.apkAsset!!.apiUrl,
        )
    }

    @Test
    fun extractsSha256AndStripsAuthHeaderOnCrossHostRedirects() {
        assertNull(UpdateVersionHelper.extractSha256("no checksum here"))
        assertTrue(
            UpdateVersionHelper.shouldForwardAuthHeader(
                "https://api.github.com/repos/a/b/releases/assets/1",
                "https://api.github.com/repos/a/b/releases/assets/2",
            )
        )
        assertFalse(
            UpdateVersionHelper.shouldForwardAuthHeader(
                "https://api.github.com/repos/a/b/releases/assets/1",
                "https://objects.githubusercontent.com/github-production-release-asset/123",
            )
        )
    }

    @Test
    fun formatsByteSizesCleanly() {
        assertEquals("512 B", UpdateVersionHelper.formatBytes(512L))
        assertEquals("2.0 KB", UpdateVersionHelper.formatBytes(2048L))
        assertEquals("2.25 MB", UpdateVersionHelper.formatBytes((2.25 * 1024 * 1024).toLong()))
    }
}
