package com.audiosync.dual

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppUpdaterTest {

    @Test
    fun comparesSemanticVersionsCorrectly() {
        assertTrue(AppUpdater.compareVersions("1.0.1", "1.0.0") > 0)
        assertTrue(AppUpdater.compareVersions("v1.2.0", "1.1.9") > 0)
        assertTrue(AppUpdater.compareVersions("2.0", "1.9.9") > 0)
        assertEquals(0, AppUpdater.compareVersions("v1.0.0", "1.0.0"))
        assertTrue(AppUpdater.compareVersions("1.0.0", "1.0.1") < 0)
    }

    @Test
    fun allowsOnlyHttpsGitHubApkUrls() {
        assertTrue(
            AppUpdater.isAllowedApkUrl(
                "https://github.com/rahulvarma9083/Audio_sync/releases/download/v1.0.1/app-debug.apk"
            )
        )
        assertTrue(
            AppUpdater.isAllowedApkUrl(
                "https://objects.githubusercontent.com/some/path/app-debug.apk"
            )
        )
        assertFalse(AppUpdater.isAllowedApkUrl("http://github.com/evil/app.apk"))
        assertFalse(AppUpdater.isAllowedApkUrl("https://evil.example.com/app.apk"))
        assertFalse(AppUpdater.isAllowedApkUrl("https://github.com/rahulvarma9083/Audio_sync/archive.zip"))
    }
}
