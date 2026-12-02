package com.arin.builder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ApkExportNamesTest {
    @Test
    fun createsTimestampedSafeName() {
        val name = ApkExportNames.fileName("Castle: Quest / Demo!", 1_796_236_560_000L)
        assertTrue(name.matches(Regex("[a-z0-9_]+_\\d{8}_\\d{6}\\.apk")))
        assertTrue(name.startsWith("castle_quest_demo_"))
    }

    @Test
    fun substitutesFallbackForNamesWithoutSafeCharacters() {
        assertEquals("app", ApkExportNames.sanitizeAppName("✨ / "))
        assertEquals("app_20261202_151600.apk", ApkExportNames.fileName("✨", 1_796_236_560_000L))
    }

    @Test
    fun resolvesSameSecondCollisionsWithoutOverwriting() {
        val occupied = mutableSetOf("castle_20261202_151600.apk", "castle_20261202_151600_1.apk")
        val next = ApkExportNames.uniqueName("Castle", 1_796_236_560_000L, occupied::contains)

        assertEquals("castle_20261202_151600_2.apk", next)
        assertNotEquals(occupied.first(), next)
    }

    @Test
    fun leavesUnoccupiedTimestampNameUnchanged() {
        assertEquals(
            "castle_20261202_151600.apk",
            ApkExportNames.uniqueName("Castle", 1_796_236_560_000L) { false },
        )
    }
}
