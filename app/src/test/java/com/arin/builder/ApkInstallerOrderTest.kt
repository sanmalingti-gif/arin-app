package com.arin.builder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ApkInstallerOrderTest {
    @Test
    fun exportsBeforeInstallIsAttempted() {
        val events = mutableListOf<String>()

        ApkInstaller.exportBeforeInstall(
            export = {
                events += "export"
                "verified-download-item"
            },
            install = { exported ->
                assertEquals("verified-download-item", exported)
                events += "install"
            },
        )

        assertEquals(listOf("export", "install"), events)
    }

    @Test
    fun failedExportPreventsInstallAttempt() {
        val events = mutableListOf<String>()

        assertThrows(IllegalStateException::class.java) {
            ApkInstaller.exportBeforeInstall(
                export = {
                    events += "export"
                    throw IllegalStateException("Downloads unavailable")
                },
                install = { events += "install" },
            )
        }

        assertEquals(listOf("export"), events)
    }
}
