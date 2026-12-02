package com.arin.builder

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale
import java.util.TimeZone

class ApkExportNamesTest {
    @Test
    fun sanitizesUnsafeNamesAndProvidesFallback() {
        assertEquals("castle_app", ApkExportNames.sanitizeAppName("  castle app/ "))
        assertEquals("app", ApkExportNames.sanitizeAppName("...///---"))
    }

    @Test
    fun filenameUsesTimestampAndCollisionSuffixWithoutReplacingTheBaseName() {
        val oldLocale = Locale.getDefault()
        val oldTimeZone = TimeZone.getDefault()
        try {
            Locale.setDefault(Locale.US)
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            val time = 1_796_229_360_000L
            assertEquals("castle_20261202_151600.apk", ApkExportNames.fileName("castle", time))
            assertEquals("castle_20261202_151600_1.apk", ApkExportNames.fileName("castle", time, 1))
        } finally {
            Locale.setDefault(oldLocale)
            TimeZone.setDefault(oldTimeZone)
        }
    }
}
