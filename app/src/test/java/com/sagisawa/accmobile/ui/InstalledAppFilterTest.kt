package com.sagisawa.accmobile.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class InstalledAppFilterTest {

    private val sample = listOf(
        InstalledAppItem("com.example.zeta", "Zeta Browser", "1.0", false, Int.MAX_VALUE, false),
        InstalledAppItem("com.watanuki.tarou", "Tarou", "1.0.0", true, 1, false),
        InstalledAppItem("com.dena.skyleap", "SkyLeap", "1.62.0", true, 0, true),
        InstalledAppItem("com.example.alpha", "Alpha App", "2.1", false, Int.MAX_VALUE, false)
    )

    @Test
    fun pinsRecommendedAppsFirst() {
        val result = InstalledAppFilter.filterAndSort(sample, query = "", recommendedOnly = false)
        assertEquals(listOf("com.dena.skyleap", "com.watanuki.tarou", "com.example.alpha", "com.example.zeta"), result.map { it.packageName })
    }

    @Test
    fun filtersByNameOrPackageCaseInsensitively() {
        assertEquals(listOf("com.dena.skyleap"), InstalledAppFilter.filterAndSort(sample, "skyleap", false).map { it.packageName })
        assertEquals(listOf("com.watanuki.tarou"), InstalledAppFilter.filterAndSort(sample, "WATANUKI.TAROU", false).map { it.packageName })
    }

    @Test
    fun filtersRecommendedOnly() {
        val result = InstalledAppFilter.filterAndSort(sample, query = "", recommendedOnly = true)
        assertEquals(listOf("com.dena.skyleap", "com.watanuki.tarou"), result.map { it.packageName })
    }
}
