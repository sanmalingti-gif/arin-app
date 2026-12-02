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
                events += "export-start"
                events += "export-complete"
                "verified-apk"
            },
            install = { exported ->
                assertEquals("verified-apk", exported)
                events += "install"
            },
        )

        assertEquals(listOf("export-start", "export-complete", "install"), events)
    }

    @Test
    fun exportFailurePreventsInstallAttempt() {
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
}
