package com.arin.builder

import org.junit.Assert.assertEquals
import org.junit.Test

class ApkInstallerOrderTest {
    @Test
    fun exportMustSucceedBeforeInstallIsAttempted() {
        val events = mutableListOf<String>()

        ApkInstaller.exportBeforeInstall(
            export = {
                events += "export"
                "verified-downloads-item"
            },
            install = { exported -> events += "install:$exported" },
        )

        assertEquals(listOf("export", "install:verified-downloads-item"), events)
    }

    @Test
    fun exportFailurePreventsInstallAttempt() {
        val events = mutableListOf<String>()

        try {
            ApkInstaller.exportBeforeInstall(
                export = {
                    events += "export"
                    throw IllegalStateException("export failed")
                },
                install = { events += "install" },
            )
        } catch (_: IllegalStateException) {
            // Expected: install must not run if export fails.
        }

        assertEquals(listOf("export"), events)
    }
}
