package com.arin.builder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class ApkExportNamesTest {
    @Test
    fun sanitizesNamesForSafeFilesystems() {
        assertEquals("castle_builder", ApkExportNames.sanitizeAppName(" Castle Builder! "))
        assertEquals("app", ApkExportNames.sanitizeAppName("..."))
    }

    @Test
    fun usesCompletionTimeAndRequiredTimestampShape() {
        val time = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply {
            timeZone = TimeZone.getDefault()
        }.format(Date(1_796_234_160_000L))
        assertEquals("castle_$time.apk", ApkExportNames.displayName("Castle", 1_796_234_160_000L, emptySet()))
    }

    @Test
    fun avoidsSameSecondNameCollisionWithoutOverwriting() {
        val first = ApkExportNames.displayName("Castle", 1_796_234_160_000L, emptySet())
        val second = ApkExportNames.displayName("Castle", 1_796_234_160_000L, setOf(first))
        assertNotEquals(first, second)
        assertEquals("${first.removeSuffix(".apk")}_1.apk", second)
    }
}
