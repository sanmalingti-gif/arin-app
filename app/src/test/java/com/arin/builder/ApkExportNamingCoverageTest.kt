package com.arin.builder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class ApkExportNamingCoverageTest {
    @Test
    fun filenameUsesSafeAppNameAndCompletionTime() {
        val timestamp = 1_796_232_960_000L
        val expectedTime = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply {
            timeZone = TimeZone.getDefault()
        }.format(Date(timestamp))

        assertEquals("castle_$expectedTime.apk", ApkExportNames.filename("Castle", timestamp))
        assertEquals("my_app_$expectedTime.apk", ApkExportNames.filename("My App!", timestamp))
        assertEquals("app_$expectedTime.apk", ApkExportNames.filename("!!!", timestamp))
    }

    @Test
    fun collisionHandlingNeverReturnsAnOccupiedFilename() {
        val timestamp = 1_796_232_960_000L
        val first = ApkExportNames.filename("Castle", timestamp)
        val second = first.removeSuffix(".apk") + "_1.apk"
        val third = first.removeSuffix(".apk") + "_2.apk"

        assertEquals(third, ApkExportNames.nextFilename("Castle", timestamp, setOf(first, second)))
        assertNotEquals(first, ApkExportNames.nextFilename("Castle", timestamp, setOf(first)))
    }

    @Test
    fun unsafeCharactersCannotBecomePathComponents() {
        assertEquals("my_app_name", ApkExportNames.sanitizeAppName("../../My App Name"))
        assertEquals("app", ApkExportNames.sanitizeAppName("..///"))
    }
}
