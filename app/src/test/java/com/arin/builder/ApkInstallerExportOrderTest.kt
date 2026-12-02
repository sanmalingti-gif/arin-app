package com.arin.builder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ApkInstallerExportOrderTest {
    @Test
    fun failedExportPreventsInstallAttempt() {
        val events = mutableListOf<String>()
        assertThrows(IllegalStateException::class.java) {
            ApkInstaller.exportBeforeInstall(
                export = {
                    events += "export"
                    throw IllegalStateException("export failed")
                },
                install = { events += "install" },
            )
        }
        assertEquals(listOf("export"), events)
    }

    @Test
    fun successfulExportPrecedesInstallAttempt() {
        val events = mutableListOf<String>()
        ApkInstaller.exportBeforeInstall(
            export = {
                events += "export"
                "verified"
            },
            install = { value ->
                assertEquals("verified", value)
                events += "install"
            },
        )
        assertEquals(listOf("export", "install"), events)
    }
}
