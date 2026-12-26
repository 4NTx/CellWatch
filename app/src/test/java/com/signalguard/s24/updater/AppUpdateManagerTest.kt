package com.signalguard.s24.updater

import com.signalguard.s24.platform.updater.AppUpdateManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdateManagerTest {

    @Test
    fun repoSlugTargetsCellWatch() {
        assertEquals("4NTx/CellWatch", AppUpdateManager.REPO_SLUG)
        assertEquals("com.signalguard.s24", AppUpdateManager.EXPECTED_PACKAGE_NAME)
        assertEquals("com.signalguard.s24.fileprovider", AppUpdateManager.FILE_PROVIDER_AUTHORITY)
    }

    @Test
    fun compareSemVer_handlesPrefixesAndMultiDigits() {
        assertTrue(AppUpdateManager.compareSemVer("v2.1.0", "2.0.0") > 0)
        assertTrue(AppUpdateManager.compareSemVer("V2.0.0", "1.99.9") > 0)
        assertTrue(AppUpdateManager.compareSemVer("2.10.0", "2.2.0") > 0)
        assertEquals(0, AppUpdateManager.compareSemVer("v2.0.0", "2.0.0"))
        assertEquals(0, AppUpdateManager.compareSemVer("2.0", "2.0.0"))
        assertTrue(AppUpdateManager.compareSemVer("1.9.9", "2.0.0") < 0)
    }

    @Test
    fun compareSemVer_ignoresPreReleaseAndBuildMetadata() {
        assertEquals(0, AppUpdateManager.compareSemVer("v2.0.0-rc1", "2.0.0"))
        assertEquals(0, AppUpdateManager.compareSemVer("2.0.0+build.42", "2.0.0"))
        assertTrue(AppUpdateManager.compareSemVer("v2.1.0-beta1", "2.0.9") > 0)
    }

    @Test
    fun isHttpsUrlString_acceptsHttpsAndRejectsHttpOrInvalid() {
        assertTrue(
            AppUpdateManager.isHttpsUrlString(
                "https://github.com/4NTx/CellWatch/releases/download/v2.0.0/CellWatch-v2.0.0-release.apk"
            )
        )
        assertFalse(
            AppUpdateManager.isHttpsUrlString(
                "http://github.com/4NTx/CellWatch/releases/download/v2.0.0/CellWatch-v2.0.0-release.apk"
            )
        )
        assertFalse(AppUpdateManager.isHttpsUrlString("file:///sdcard/update.apk"))
        assertFalse(AppUpdateManager.isHttpsUrlString("https://"))
        assertFalse(AppUpdateManager.isHttpsUrlString(""))
    }

    @Test
    fun normalizeVersion_stripsLeadingV() {
        assertEquals("2.0.0", AppUpdateManager.normalizeVersion("v2.0.0"))
        assertEquals("2.0.0", AppUpdateManager.normalizeVersion("  V2.0.0  "))
        assertEquals("2.0.0", AppUpdateManager.normalizeVersion("2.0.0"))
    }
}
