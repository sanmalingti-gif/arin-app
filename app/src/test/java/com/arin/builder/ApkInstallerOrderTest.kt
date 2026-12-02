package com.arin.builder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class ApkInstallerOrderTest {
    @Test
    fun exportCompletesBeforeInstallIsAttempted() {
        val events = mutableListOf<String>()

        ApkInstaller.exportBeforeInstall(
            export = {
                events += "export"
                "verified-downloads-apk"
            },
            install = { exported -> events += "install:$exported" },
        )

        assertEquals(listOf("export", "install:verified-downloads-apk"), events)
    }

    @Test
    fun failedExportPreventsInstallAttempt() {
        var attemptedInstall = false

        runCatching {
            ApkInstaller.exportBeforeInstall(
                export = { throw IllegalStateException("export failed") },
                install = { attemptedInstall = true },
            )
        }

        assertFalse(attemptedInstall)
    }
}
