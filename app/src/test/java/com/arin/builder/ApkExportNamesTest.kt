package com.arin.builder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.Locale

class ApkExportNamesTest {
    private fun time(year: Int, month: Int, day: Int, hour: Int, minute: Int, second: Int): Long =
        Calendar.getInstance().apply {
            clear()
            set(year, month - 1, day, hour, minute, second)
        }.timeInMillis

    @Test
    fun sanitizesNameAndUsesCompletionTimestamp() {
        assertEquals(
            "castle_winter_${ApkExportNames.timestamp(time(2026, 12, 2, 15, 16, 0))}.apk",
            ApkExportNames.fileName("Castle: / Winter!", time(2026, 12, 2, 15, 16, 0)),
        )
    }

    @Test
    fun fallsBackToSafeNameWhenNoCharactersCanBeUsed() {
        assertEquals(
            "app_${ApkExportNames.timestamp(0L)}.apk",
            ApkExportNames.fileName("///", 0L),
        )
    }

    @Test
    fun collisionGetsDistinctNameWithoutOverwriting() {
        val completion = time(2026, 12, 2, 15, 16, 0)
        val original = ApkExportNames.fileName("Castle", completion)
        val next = ApkExportNames.uniqueFileName("Castle", completion, setOf(original))
        assertEquals("${original.removeSuffix(".apk")}_2.apk", next)
        assertNotEquals(original, next)
    }

    @Test
    fun collisionCheckIsCaseInsensitive() {
        val next = ApkExportNames.uniqueFileName(
            "My App",
            0L,
            setOf(ApkExportNames.fileName("My App", 0L).uppercase(Locale.ROOT)),
        )
        assertEquals("${ApkExportNames.fileName("My App", 0L).removeSuffix(".apk")}_2.apk", next)
    }

    @Test
    fun sanitizationDoesNotDependOnDeviceLocale() {
        val before = Locale.getDefault()
        try {
            Locale.setDefault(Locale.forLanguageTag("tr-TR"))
            assertTrue(ApkExportNames.fileName("ITEM", 0L).startsWith("item_"))
        } finally {
            Locale.setDefault(before)
        }
    }
}
