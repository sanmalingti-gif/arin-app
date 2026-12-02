package com.arin.builder

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class ApkInstallerOrderTest {
    @Test
    fun exportCompletesBeforeInstallAttempt() {
        val calls = mutableListOf<String>()

        ApkInstaller.exportBeforeInstall(
            export = {
                calls += "export"
                "verified-downloads-item"
            },
            install = { exported ->
                assertEquals("verified-downloads-item", exported)
                calls += "install"
            },
        )

        assertEquals(listOf("export", "install"), calls)
    }

    @Test
    fun failedExportPreventsInstallAttempt() {
        val calls = mutableListOf<String>()

        try {
            ApkInstaller.exportBeforeInstall(
                export = {
                    calls += "export"
                    error("Downloads export failed")
                },
                install = { calls += "install" },
            )
            fail("Expected the export error to be rethrown.")
        } catch (expected: IllegalStateException) {
            assertEquals("Downloads export failed", expected.message)
        }

        assertEquals(listOf("export"), calls)
    }
}
