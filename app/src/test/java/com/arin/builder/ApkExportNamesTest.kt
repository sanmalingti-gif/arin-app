package com.arin.builder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ApkExportNamesTest {
    @Test
    fun createsTimestampedFilesystemSafeName() {
        val time = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
            .parse("20261202_151600")!!
            .time

        assertEquals("castle_20261202_151600.apk", ApkExportNames.baseName("Castle", time))
        assertEquals("my_app_name_20261202_151600.apk", ApkExportNames.baseName("../My App Name.apk", time))
    }

    @Test
    fun fallsBackForAnEmptyOrUnsafeName() {
        assertEquals("app_20261202_151600.apk", ApkExportNames.baseName("...___", 1796224560000L))
    }

    @Test
    fun choosesAnotherNameOnCollisionWithoutOverwriting() {
        val time = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
            .parse("20261202_151600")!!
            .time
        val existing = setOf(
            "castle_20261202_151600.apk",
            "castle_20261202_151600_1.apk",
        )

        val picked = ApkExportNames.uniqueName("Castle", time) { it in existing }

        assertEquals("castle_20261202_151600_2.apk", picked)
    }

    @Test
    fun leavesTheBaseNameWhenThereIsNoCollision() {
        val time = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
            .parse("20261202_151600")!!
            .time

        val picked = ApkExportNames.uniqueName("Castle", time) { false }

        assertEquals("castle_20261202_151600.apk", picked)
    }

    @Test
    fun everyGeneratedNameEndsWithApkAndContainsNoPathSeparators() {
        val name = ApkExportNames.baseName("../../Funny app: name", 1796224560000L)

        assertTrue(name.endsWith(".apk"))
        assertTrue(!name.contains('/'))
        assertTrue(!name.contains('\\'))
        assertTrue(!name.contains(':'))
    }
}
