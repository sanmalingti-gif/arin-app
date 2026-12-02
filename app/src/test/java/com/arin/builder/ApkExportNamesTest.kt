package com.arin.builder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class ApkExportNamesTest {
    @Test
    fun usesSafeNameAndFullCompletionTimestamp() {
        val time = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }.parse("20261202_151623")!!.time
        val actual = ApkExportNames.fileName("Castle: / *", time)
        assertEquals("castle_20261202_151623.apk", actual)
        assertTrue(actual.matches(Regex("[a-z0-9._-]+_\\d{8}_\\d{6}\\.apk")))
    }

    @Test
    fun collisionUsesAnotherNameInsteadOfOverwriting() {
        val time = 1_796_225_776_000L
        val first = ApkExportNames.fileName("Castle", time)
        val second = ApkExportNames.fileName("Castle", time, 1)
        assertTrue(first.endsWith(".apk"))
        assertTrue(second.startsWith(first.removeSuffix(".apk") + "_1"))
        assertTrue(first != second)
    }
}
