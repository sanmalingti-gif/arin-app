package com.arin.builder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ApkExportNamesTest {
    @Test
    fun sanitizesUnsafeNamesAndProvidesFallback() {
        assertEquals("castle_quest", ApkExportNames.sanitizeAppName(" Castle Quest! "))
        assertEquals("app", ApkExportNames.sanitizeAppName(" .. / "))
        assertFalse(ApkExportNames.fileName("../Castle Quest", 0L).contains('/'))
    }

    @Test
    fun usesTheRequestedTimestampFormat() {
        assertEquals("castle_20261202_151600.apk", ApkExportNames.fileName("Castle", 1_796_220_960_000L))
    }

    @Test
    fun collisionsUseAnotherNameWithoutReusingTheExistingName() {
        val taken = mutableSetOf("castle_20261202_151600.apk")
        val next = ApkExportNames.uniqueFileName("Castle", 1_796_220_960_000L) { taken.contains(it) }

        assertEquals("castle_20261202_151600_1.apk", next)
        taken += next
        assertEquals(
            "castle_20261202_151600_2.apk",
            ApkExportNames.uniqueFileName("Castle", 1_796_220_960_000L) { taken.contains(it) },
        )
        assertTrue(taken.contains("castle_20261202_151600.apk"))
    }
}
