package com.arin.builder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ApkInstallerOrderTest {
    @Test
    fun exportCompletesBeforeInstallIsAttempted() {
        val events = mutableListOf<String>()

        ApkInstaller.exportBeforeInstall(
            export = {
                events += "export"
                "verified-downloads-item"
            },
            install = { exported ->
                assertEquals("verified-downloads-item", exported)
                events += "install"
            },
        )

        assertEquals(listOf("export", "install"), events)
    }

    @Test
    fun failedExportPreventsAnyInstallAttempt() {
        val events = mutableListOf<String>()

        assertThrows(IllegalStateException::class.java) {
            ApkInstaller.exportBeforeInstall<String>(
                export = {
                    events += "export"
                    throw IllegalStateException("Downloads export failed")
                },
                install = { events += "install" },
            )
        }

        assertEquals(listOf("export"), events)
    }
}
