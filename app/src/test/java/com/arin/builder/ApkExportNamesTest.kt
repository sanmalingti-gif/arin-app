package com.arin.builder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ApkExportNamesTest {
    @Test
    fun sanitizesUnsafeAppNames() {
        assertEquals("castle_app", ApkExportNames.sanitizeAppName("  Castle / App  "))
        assertEquals("app", ApkExportNames.sanitizeAppName("你好"))
    }

    @Test
    fun usesTheCompletionTimeInTheName() {
        val completionTime = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
            .parse("20261202_151623")!!
            .time
        assertEquals(
            "castle_20261202_151623.apk",
            ApkExportNames.fileName("Castle", completionTime),
        )
    }

    @Test
    fun collisionNamesDoNotOverwriteTheFirstName() {
        val completedAt = Date(1_797_000_000_000L).time
        val original = ApkExportNames.fileName("Castle", completedAt)
        val collision = ApkExportNames.fileName("Castle", completedAt, 1)
        assertNotEquals(original, collision)
        assertEquals(original.removeSuffix(".apk") + "_1.apk", collision)
    }
}
