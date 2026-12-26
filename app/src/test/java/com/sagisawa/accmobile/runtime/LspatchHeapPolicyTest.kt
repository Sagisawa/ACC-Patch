package com.sagisawa.accmobile.runtime

import org.junit.Assert.assertEquals
import org.junit.Test

class LspatchHeapPolicyTest {

    @Test
    fun uses256MbForStandardApkOrLowRamDevice() {
        assertEquals(256, LspatchHeapPolicy.chooseHeapMb(26L * 1024 * 1024, 12288L))
        assertEquals(256, LspatchHeapPolicy.chooseHeapMb(120L * 1024 * 1024, 4096L))
    }

    @Test
    fun scalesHeapForLargeApksWhenRamAllows() {
        assertEquals(384, LspatchHeapPolicy.chooseHeapMb(120L * 1024 * 1024, 6144L))
        assertEquals(512, LspatchHeapPolicy.chooseHeapMb(120L * 1024 * 1024, 12288L))
    }
}
