package com.pulsarnav.app.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateCheckerTest {

    @Test
    fun isUpdateAvailable_comparesSemanticVersionsCorrectly() {
        assertTrue(AppUpdateChecker.isUpdateAvailable("1.3.20", "v1.3.21"))
        assertTrue(AppUpdateChecker.isUpdateAvailable("1.3.20", "1.4.0"))
        assertTrue(AppUpdateChecker.isUpdateAvailable("1.3", "1.3.1"))
        assertFalse(AppUpdateChecker.isUpdateAvailable("1.3.23", "v1.3.23"))
        assertFalse(AppUpdateChecker.isUpdateAvailable("1.3.23", "v1.3.22"))
        assertFalse(AppUpdateChecker.isUpdateAvailable("2.0.0", "1.9.9"))
    }

    @Test
    fun parseReleaseJson_extractsApkAssetUrlAndFallsBackCleanly() {
        val withApk = """
            {
              "tag_name": "v1.3.25",
              "html_url": "https://github.com/nikhilmaity00/pulsarnav/releases/tag/v1.3.25",
              "assets": [
                {
                  "name": "PulsarNav-1.3.25.apk",
                  "browser_download_url": "https://github.com/nikhilmaity00/pulsarnav/releases/download/v1.3.25/PulsarNav-1.3.25.apk"
                }
              ]
            }
        """.trimIndent()
        val parsedWithApk = AppUpdateChecker.parseReleaseJson(withApk)
        assertNotNull(parsedWithApk)
        assertEquals("v1.3.25", parsedWithApk?.tagName)
        assertEquals(
            "https://github.com/nikhilmaity00/pulsarnav/releases/download/v1.3.25/PulsarNav-1.3.25.apk",
            parsedWithApk?.apkDownloadUrl
        )

        val withoutApk = """
            {
              "tag_name": "v1.3.25",
              "html_url": "https://github.com/nikhilmaity00/pulsarnav/releases/tag/v1.3.25",
              "assets": []
            }
        """.trimIndent()
        val parsedWithoutApk = AppUpdateChecker.parseReleaseJson(withoutApk)
        assertNotNull(parsedWithoutApk)
        assertNull(parsedWithoutApk?.apkDownloadUrl)
        assertEquals(
            "https://github.com/nikhilmaity00/pulsarnav/releases/tag/v1.3.25",
            parsedWithoutApk?.htmlUrl
        )
    }

    @Test
    fun shouldRunDailyAutoCheck_respectsEnabledSnoozeAnd24HourInterval() {
        val dayMs = AppUpdateChecker.DAILY_CHECK_INTERVAL_MS
        val now = 10_000_000_000L

        assertFalse(AppUpdateChecker.shouldRunDailyAutoCheck(false, 0L, 0L, now))
        assertFalse(AppUpdateChecker.shouldRunDailyAutoCheck(true, 0L, now + 60_000L, now))
        assertFalse(AppUpdateChecker.shouldRunDailyAutoCheck(true, now - (dayMs - 1000L), 0L, now))
        assertTrue(AppUpdateChecker.shouldRunDailyAutoCheck(true, 0L, 0L, now))
        assertTrue(AppUpdateChecker.shouldRunDailyAutoCheck(true, now - dayMs, now - 1L, now))
    }
}
