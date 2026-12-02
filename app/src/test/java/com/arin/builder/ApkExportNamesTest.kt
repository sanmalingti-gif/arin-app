package com.arin.builder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class ApkExportNamesTest {
    @Test
    fun sanitizesAppNameAndUsesCompletionTimestamp() {
        val time = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.parse("20261202_151600")!!.time

        val filename = ApkExport.uniqueName(" Castle: Quest / Edition! ", time) { false }

        assertEquals("castle_quest_edition_20261202_1516${"00"}.apk", filename)
    }

    @Test
    fun findsAFreeNameWithoutOverwritingEarlierApks() {
        val time = Date(1_765_000_000_000L).time
        val existing = setOf(
            ApkExport.uniqueName("Castle", time) { false },
            ApkExport.uniqueName("Castle", time) { false }.replace(".apk", "_1.apk"),
        )

        val result = ApkExport.uniqueName("Castle", time) { it in existing }

        assertTrue(result.endsWith("_2.apk"))
        assertTrue(result.startsWith("castle_"))
    }

    @Test
    fun unsafeOrBlankNamesGetASafeFallback() {
        assertEquals("app_20261202_151600.apk", ApkExport.uniqueName("🔥 !!!", 1_嬅, { false }))
    }
}
