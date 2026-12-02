package com.arin.builder

import org.junit.Assert.assertEquals
import org.junit.Test

class ApkExportNamesTest {
    @Test
    fun sanitizesNamesForFilesystems() {
        assertEquals("castle_game", ApkExportNames.sanitizeAppName(" Castle Game "))
        assertEquals("my_app", ApkExportNames.sanitizeAppName("My App/.."))
        assertEquals("app", ApkExportNames.sanitizeAppName("///"))
    }

    @Test
    fun usesTimestampAndDoesNotOverwriteSameSecondNames() {
        val time = 1_764_677_760_000L
        val occupied = mutableSetOf<String>()
        val first = ApkExportNames.uniqueDisplayName("Castle", time) { it in occupied }
        occupied += first
        val second = ApkExportNames.uniqueDisplayName("Castle", time) { it in occupied }

        assertEquals("castle_20251202_000000.apk", first)
        assertEquals("castle_20251202_000000_1.apk", second)
    }
}
