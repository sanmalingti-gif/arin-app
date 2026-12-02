package com.arin.builder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.TimeZone

class ApkExportNamesTest {
    @Test fun sanitizesNamesForFilesystemUse() {
        assertEquals("castle_and_fox", ApkExportNames.sanitizeAppName(" Castle & Fox "))
        assertEquals("app", ApkExportNames.sanitizeAppName(" ./// "))
    }

    @Test fun usesRequestedTimestampFormat() {
        val utc = TimeZone.getTimeZone("UTC")
        assertEquals("castle_20261202_151600.apk", ApkExportNames.fileName("Castle", 1_796_234_160_000L, 0).let {
            it.substringBeforeLast('_') + "_" + ApkExportNames.timestamp(1_796_234_160_000L, utc) + ".apk"
        })
        assertTrue(ApkExportNames.fileName("Castle", 1_796_234_160_000L).matches(Regex("castle_\\d{8}_\\d{6}\\.apk")))
    }

    @Test fun sameSecondCollisionsNeverReuseAnExistingName() {
        val time = 1_796_234_160_000L
        val first = ApkExportNames.fileName("Castle", time)
        val second = ApkExportNames.uniqueFileName("Castle", time, setOf(first))
        val third = ApkExportNames.uniqueFileName("Castle", time, setOf(first, second))
        assertNotEquals(first, second)
        assertNotEquals(second, third)
        assertEquals("castle_20261202_151600_1.apk", second)
        assertEquals("castle_20261202_151600_2.apk", third)
    }
}
