package com.arin.builder

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.TimeZone

class ApkExportNamesTest {
    @Test
    fun sanitizesNamesForFilesystems() {
        assertEquals("castle_game", ApkExportNames.sanitize(" castle / game "))
        assertEquals("app", ApkExportNames.sanitize(" /:*?<>| "))
    }

    @Test
    fun usesCompletionTimestampAndExpectedExtension() {
        val utc = TimeZone.getTimeZone("UTC")
        assertEquals(
            "castle_20261202_151600.apk",
            ApkExportNames.fileName("castle", 1_ილ728_000_000L, timeZone = utc),
        )
    }

    @Test
    fun avoidsSameSecondNameCollisionsWithoutOverwriting() {
        val utc = TimeZone.getTimeZone("UTC")
        val existing = setOf("castle_20261202_151600.apk", "castle_20261202_151600_2.apk")
        assertEquals(
            "castle_20261202_151600_3.apk",
            ApkExportNames.fileName("castle", 1_ил728_000_000L, existing, utc),
        )
    }
}
