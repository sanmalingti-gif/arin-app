package com.arin.builder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ApkExportNamesTest {
    @Test
    fun sanitizesUnsafeNames() {
        assertEquals("castle", ApkExportNames.sanitizeAppName("Castle"))
        assertEquals("my_game_v2", ApkExportNames.sanitizeAppName(" My Game v2! "))
        assertEquals("app", ApkExportNames.sanitizeAppName(" 💥 "))
    }

    @Test
    fun usesCompletionTimeInRequestedFormat() {
        assertEquals("castle_20261202_151600.apk", ApkExportNames.uniqueName("Castle", 1_796_224_560_000L) { false })
    }

    @Test
    fun avoidsOverwritingSameSecondNames() {
        val used = mutableSetOf<String>()
        val first = ApkExportNames.uniqueName("Castle", 1_796_224_560_000L) { it in used }.also(used::add)
        val second = ApkExportNames.uniqueName("Castle", 1_796_224_560_000L) { it in used }.also(used::add)
        val third = ApkExportNames.uniqueName("Castle", 1_796_224_560_000L) { it in used }.also(used::add)

        assertEquals("castle_20261202_151600.apk", first)
        assertEquals("castle_20261202_151600_1.apk", second)
        assertEquals("castle_20261202_151600_2.apk", third)
        assertEquals(3, used.size)
    }

    @Test
    fun generatedNamesAreFilesystemSafe() {
        val name = ApkExportNames.uniqueName("Castle: ?/<>", 1_796_224_560_000L) { false }
        assertTrue(name.matches(Regex("[a-z0-9_-]+\\.apk")))
        assertFalse(name.contains('/'))
    }
}
