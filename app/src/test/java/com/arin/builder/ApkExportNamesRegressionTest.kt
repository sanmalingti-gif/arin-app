package com.arin.builder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class ApkExportNamesRegressionTest {
    @Test
    fun namesUseSafeAppNameAndCompletionTime() {
        val time = 1_796_236_560_000L
        val expectedTime = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply {
            timeZone = TimeZone.getDefault()
        }.format(Date(time))

        val result = ApkExportNames.fileName("../Castle: Quest", time)

        assertEquals("castle_quest_$expectedTime.apk", result)
        assertFalse(result.contains('/'))
        assertFalse(result.contains(':'))
    }

    @Test
    fun sameSecondCollisionUsesAnotherNameWithoutReplacingTheFirst() {
        val time = 1_796_236_560_000L
        val existing = mutableSetOf(ApkExportNames.fileName("Castle", time))
        val next = ApkExportNames.uniqueName("Castle", time, existing::contains)

        assertEquals(ApkExportNames.fileName("Castle", time, 1), next)
        assertTrue(existing.contains(ApkExportNames.fileName("Castle", time)))
        assertFalse(existing.contains(next))
    }

    @Test
    fun blankOrUnsafeNamesStillProduceAUsableFilename() {
        assertEquals("app_20261202_151600.apk", ApkExportNames.fileName("***", 1_ iki))
    }
}
