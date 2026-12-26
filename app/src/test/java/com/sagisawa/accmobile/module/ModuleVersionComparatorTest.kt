package com.sagisawa.accmobile.module

import org.junit.Assert.assertFalse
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
}
