package com.fancywan.fabriclink.update

import com.fancywan.fabriclink.api.AppError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ManifestTest {
    private fun manifest(version: String, url: String = "https://updates.example.com/FabricLink-$version.apk", key: String = "android-arm64") =
        """{"version":"$version","notes":"FabricLink $version","pub_date":"2026-12-01T00:00:00Z","platforms":{
            "windows-x86_64":{"url":"https://updates.example.com/setup.exe","signature":"w"},
            "$key":{"url":"$url","signature":"sig"}}}"""

    private fun invalid(block: () -> Unit) {
        try {
            block(); fail("expected update_invalid")
        } catch (e: AppError) {
            assertEquals("update_invalid", e.code)
        }
    }

    @Test fun offersANewerVersionForThisPlatform() {
        val u = UpdateManifest.parse(manifest("0.2.0"), "0.1.0", "android-arm64")!!
        assertEquals(UpdateInfo("0.2.0", "FabricLink 0.2.0", "2026-12-01T00:00:00Z", "https://updates.example.com/FabricLink-0.2.0.apk", "sig"), u)
        assertEquals("android-x86_64", UpdateManifest.platformKey("x86_64"))
        assertEquals("android-arm64", UpdateManifest.platformKey("arm64-v8a"))
        assertNull(UpdateManifest.platformKey("armeabi-v7a"))
    }

    @Test fun sameOrOlderVersionIsNotOffered() {
        assertNull(UpdateManifest.parse(manifest("0.1.0"), "0.1.0", "android-arm64"))
        assertNull(UpdateManifest.parse(manifest("0.0.9"), "0.1.0", "android-arm64"))
        assertNull(UpdateManifest.parse(manifest("garbage"), "0.1.0", "android-arm64"))
    }

    @Test fun otherPlatformsOnlyIsNotAnUpdate() {
        assertNull(UpdateManifest.parse(manifest("0.2.0", key = "darwin-universal"), "0.1.0", "android-arm64"))
        assertNull(UpdateManifest.parse(manifest("0.2.0"), "0.1.0", null))
    }

    @Test fun refusesAnUpdateNotServedOverHttps() {
        invalid { UpdateManifest.parse(manifest("0.2.0", url = "http://updates.example.com/a.apk"), "0.1.0", "android-arm64") }
        invalid { UpdateManifest.parse(manifest("0.2.0", url = "file:///sdcard/a.apk"), "0.1.0", "android-arm64") }
    }

    @Test fun malformedManifests() {
        invalid { UpdateManifest.parse("<html>", "0.1.0", "android-arm64") }
        invalid { UpdateManifest.parse("""{"platforms":{}}""", "0.1.0", "android-arm64") }
        invalid { UpdateManifest.parse("""{"version":"0.2.0"}""", "0.1.0", "android-arm64") }
        invalid { UpdateManifest.parse("""{"version":"0.2.0","platforms":{"android-arm64":"x"}}""", "0.1.0", "android-arm64") }
        invalid { UpdateManifest.parse("""{"version":"0.2.0","platforms":{"android-arm64":{"url":"https://a.example/x"}}}""", "0.1.0", "android-arm64") }
        invalid { UpdateManifest.parse("""{"version":"0.2.0","platforms":{"android-arm64":{"signature":"s"}}}""", "0.1.0", "android-arm64") }
    }

    @Test fun versionOrderAsOnTheDesktop() {
        assertTrue(UpdateManifest.isNewer("0.2.0", "0.1.9"))
        assertTrue(UpdateManifest.isNewer("v1.0.0", "0.9.9"))
        assertTrue(UpdateManifest.isNewer("0.1.10", "0.1.9"))
        assertTrue(UpdateManifest.isNewer("0.1.0.1", "0.1.0"))
        assertFalse(UpdateManifest.isNewer("0.1.0", "0.1.0"))
        assertFalse(UpdateManifest.isNewer("0.1.0-rc.2", "0.1.0"))
        assertFalse(UpdateManifest.isNewer("0.0.9", "0.1.0"))
        assertFalse(UpdateManifest.isNewer("garbage", "0.1.0"))
        assertFalse(UpdateManifest.isNewer("0.2.0", "garbage"))
        assertFalse(UpdateManifest.isNewer("1..0", "0.1.0"))
    }
}
