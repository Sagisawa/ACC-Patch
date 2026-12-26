package com.sagisawa.accmobile.ui

import java.util.Locale

data class InstalledAppItem(
    val packageName: String,
    val label: String,
    val versionName: String,
    val isRecommended: Boolean,
    val recommendedRank: Int,
    val isSplit: Boolean
)

object InstalledAppFilter {

    val PREFERRED_PACKAGES: List<String> = listOf(
        "com.dena.skyleap",
        "mark.via.gp",
        "mark.via",
        "com.watanuki.tarou"
    )

    fun filterAndSort(
        items: List<InstalledAppItem>,
        query: String,
        recommendedOnly: Boolean
    ): List<InstalledAppItem> {
        val needle = query.trim().lowercase(Locale.ROOT)
        return items
            .asSequence()
            .filter { !recommendedOnly || it.isRecommended }
            .filter { item ->
                needle.isEmpty() ||
                    item.label.lowercase(Locale.ROOT).contains(needle) ||
                    item.packageName.lowercase(Locale.ROOT).contains(needle)
            }
            .sortedWith(
                compareBy<InstalledAppItem> { it.recommendedRank }
                    .thenBy { it.label.lowercase(Locale.ROOT) }
                    .thenBy { it.packageName }
            )
            .toList()
    }
}
