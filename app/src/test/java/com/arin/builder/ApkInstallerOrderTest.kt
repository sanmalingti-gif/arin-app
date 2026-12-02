package com.arin.builder

import org.junit.Assert.assertEquals
import org.junit.Test

class ApkInstallerOrderTest {
    @Test fun installCallbackRunsOnlyAfterSuccessfulExport() {
        val order = mutableListOf<String>()
        ApkInstaller.exportBeforeInstall(
            export = {
                order += "export"
                "verified-downloads-item"
            },
            install = { exported ->
                assertEquals("verified-downloads-item", exported)
                order += "install"
            },
        )
        assertEquals(listOf("export", "install"), order)
    }

    @Test fun failedExportPreventsInstallAttempt() {
        val order = mutableListOf<String>()
        try {
            ApkInstaller.exportBeforeInstall<String>(
                export = {
                    order += "export"
                    throw IllegalStateException("export failed")
                },
                install = { order += "install" },
            )
        } catch (_: IllegalStateException) {
            // An export failure must stop the pipeline before installation.
        }
        assertEquals(listOf("export"), order)
    }
}
