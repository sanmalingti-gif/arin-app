package com.arin.builder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ApkDownloadsPipelineTest {
    @Test
    fun filenameUsesSanitizedNameAndCompletionTime() {
        val time = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
            .parse("20261202_151600")!!
            .time

        assertEquals("castle_20261202_151600.apk", ApkExportNames.fileName("Castle!", time))
        assertEquals("my_cool_app_20261202_151600.apk", ApkExportNames.fileName("My Cool App", time))
    }

    @Test
    fun unsafeOrEmptyNamesBecomeFilesystemSafe() {
        assertEquals("my_app", ApkExportNames.sanitizeAppName(" My App / "))
        assertEquals("app", ApkExportNames.sanitizeAppName("///"))
        assertFalse(ApkExportNames.fileName("../castle", 0L).contains('/'))
    }

    @Test
    fun sameSecondCollisionGetsANewNameWithoutReplacingTheFirst() {
        val existing = mutableSetOf("castle_20261202_151600.apk")
        val result = ApkExportNames.uniqueName("Castle", timestamp(), existing::contains)

        assertEquals("castle_20261202_151600_1.apk", result)
        assertTrue(existing.contains("castle_20261202_151600.apk"))
    }

    @Test
    fun subsequentCollisionsContinueNumbering() {
        val existing = mutableSetOf(
            "castle_20261202_151600.apk",
            "castle_20261202_151600_1.apk",
            "castle_20261202_151600_2.apk",
        )

        assertEquals(
            "castle_20261202_151600_3.apk",
            ApkExportNames.uniqueName("Castle", timestamp(), existing::contains),
        )
    }

    @Test
    fun exportCompletesBeforeInstallIsAttempted() {
        val order = mutableListOf<String>()

        ApkInstaller.exportBeforeInstall(
            export = {
                order += "export"
                "verified Downloads item"
            },
            install = { item ->
                assertEquals("verified Downloads item", item)
                order += "install"
            },
        )

        assertEquals(listOf("export", "install"), order)
    }

    @Test
    fun failedExportPreventsInstallAttempt() {
        var installAttempted = false

        runCatching {
            ApkInstaller.exportBeforeInstall<String>(
                export = { throw IllegalStateException("export failed") },
                install = { installAttempted = true },
            )
        }

        assertFalse(installAttempted)
    }

    private fun timestamp(): Long =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).parse("20261202_151600")!!.time
}
