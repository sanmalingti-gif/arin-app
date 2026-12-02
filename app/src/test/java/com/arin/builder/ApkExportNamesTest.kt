package com.arin.builder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ApkExportNamesTest {
    @Test
    fun sanitizesNamesForFilesystems() {
        assertEquals("castle_game", ApkExportNames.sanitizeAppName("  Castle / Game  "))
        assertEquals("app", ApkExportNames.sanitizeAppName("..///"))
    }

    @Test
    fun formatsCompletionTimeAndCollisionSuffixes() {
        val time = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.ROOT)
            .parse("20261202_151623")!!.time

        assertEquals("castle_20261202_151623.apk", ApkExportNames.fileName("Castle", time))
        assertEquals("castle_20261202_151623_2.apk", ApkExportNames.fileName("Castle", time, 2))
    }

    @Test
    fun choosesAnUnusedNameWithoutOverwritingAnExistingOne() {
        val existing = setOf(
            "castle_20261202_151623.apk",
            "castle_20261202_151623_1.apk",
        )
        val time = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.ROOT)
            .parse("20261202_151623")!!.time

        val result = ApkExportNames.availableFileName("Castle", time, existing::contains)

        assertEquals("castle_20261202_151623_2.apk", result)
        assertTrue(existing.contains("castle_20261202_151623.apk"))
        assertFalse(existing.contains(result))
    }
}
