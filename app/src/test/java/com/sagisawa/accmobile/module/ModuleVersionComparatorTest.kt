package com.sagisawa.accmobile.module

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModuleVersionComparatorTest {

    @Test
    fun detectsNewerRemoteSemver() {
        assertTrue(ModuleVersionComparator.isRemoteNewer("2.6.2", "v2.6.3"))
        assertTrue(ModuleVersionComparator.isRemoteNewer("2.6.2", "v2.7.0"))
        assertTrue(ModuleVersionComparator.isRemoteNewer("2.6.2", "v3.0.0"))
        assertTrue(ModuleVersionComparator.isRemoteNewer("", "v2.6.2"))
    }

    @Test
    fun ignoresEqualOrOlderRemoteSemver() {
        assertFalse(ModuleVersionComparator.isRemoteNewer("2.6.2", "v2.6.2"))
        assertFalse(ModuleVersionComparator.isRemoteNewer("2.6.3", "v2.6.2"))
        assertFalse(ModuleVersionComparator.isRemoteNewer("2.6.2", "invalid"))
    }

    @Test
    fun enforcesCacheRefreshTtl() {
        val ttl = ModuleManager.CHECK_TTL_MS
        assertTrue(ModuleVersionComparator.shouldRefreshCache(0L, 1_000L, ttl))
        assertTrue(ModuleVersionComparator.shouldRefreshCache(5_000L, 4_000L, ttl))
        assertFalse(ModuleVersionComparator.shouldRefreshCache(1_000L, 1_000L + ttl - 1L, ttl))
        assertTrue(ModuleVersionComparator.shouldRefreshCache(1_000L, 1_000L + ttl, ttl))
    }

    @Test
    fun parsesValidReleaseRedirectLocationsOnly() {
        assertEquals(
            "v2.6.2",
            ModuleReleaseHelper.extractTagFromLocation("https://github.com/Sagisawa/GBF-Accelerator/releases/tag/v2.6.2")
        )
        assertNull(ModuleReleaseHelper.extractTagFromLocation("http://github.com/Sagisawa/GBF-Accelerator/releases/tag/v2.6.2"))
        assertNull(ModuleReleaseHelper.extractTagFromLocation("https://evil.example/Sagisawa/GBF-Accelerator/releases/tag/v2.6.2"))
        assertNull(ModuleReleaseHelper.extractTagFromLocation("https://github.com/Sagisawa/GBF-Accelerator/releases/tag/../v2.6.2"))
        assertNull(ModuleReleaseHelper.extractTagFromLocation("https://github.com/Sagisawa/GBF-Accelerator/releases/tag/-v2.6.2"))
    }

    @Test
    fun buildsFallbackInfoPreservingCachedDigestWhenTagMatches() {
        val cached = RemoteModuleInfo(
            tag = "v2.6.2",
            versionName = "2.6.2",
            assetName = "GBF_Accelerator_v2.6.2_Xposed_arm64.apk",
            downloadUrl = "https://github.com/Sagisawa/GBF-Accelerator/releases/download/v2.6.2/GBF_Accelerator_v2.6.2_Xposed_arm64.apk",
            sha256 = "abc123",
            etag = "\"etag-1\""
        )
        assertEquals(cached, ModuleReleaseHelper.buildFallbackRemoteInfo("v2.6.2", cached))

        val newer = ModuleReleaseHelper.buildFallbackRemoteInfo("v2.6.3", cached)
        assertEquals("v2.6.3", newer?.tag)
        assertEquals("2.6.3", newer?.versionName)
        assertEquals("GBF_Accelerator_v2.6.3_Xposed_arm64.apk", newer?.assetName)
        assertEquals(
            "https://github.com/Sagisawa/GBF-Accelerator/releases/download/v2.6.3/GBF_Accelerator_v2.6.3_Xposed_arm64.apk",
            newer?.downloadUrl
        )
        assertNull(newer?.sha256)
    }

    @Test
    fun validatesTrustedDownloadAndRedirectHosts() {
        assertTrue(
            ModuleReleaseHelper.isTrustedDownloadUrl(
                "https://github.com/Sagisawa/GBF-Accelerator/releases/download/v2.6.2/GBF_Accelerator_v2.6.2_Xposed_arm64.apk"
            )
        )
        assertFalse(
            ModuleReleaseHelper.isTrustedDownloadUrl(
                "https://github.com/Sagisawa/GBF-Accelerator/releases/download/../v2.6.2/a.apk"
            )
        )
        assertFalse(ModuleReleaseHelper.isTrustedDownloadUrl("https://evil.example/a.apk"))

        assertTrue(ModuleReleaseHelper.isAllowedRedirectUrl("https://release-assets.githubusercontent.com/foo/bar"))
        assertTrue(ModuleReleaseHelper.isAllowedRedirectUrl("https://github.com/Sagisawa/GBF-Accelerator/releases/download/v2.6.2/a.apk"))
        assertFalse(ModuleReleaseHelper.isAllowedRedirectUrl("http://release-assets.githubusercontent.com/foo/bar"))
        assertFalse(ModuleReleaseHelper.isAllowedRedirectUrl("https://notgithubusercontent.com/foo"))
        assertTrue(ModuleReleaseHelper.isRateLimitStatus(403))
        assertTrue(ModuleReleaseHelper.isRateLimitStatus(429))
        assertFalse(ModuleReleaseHelper.isRateLimitStatus(404))
    }
}
