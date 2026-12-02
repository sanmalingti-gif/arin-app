package com.arin.builder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ApkInstallerOrderTest {
    @Test
    fun exportCompletesBeforeInstallIsAttempted() {
        val calls = mutableListOf<String>()

        ApkInstaller.exportBeforeInstall(
            export = {
                calls += "export-start"
                calls += "export-verified"
                "verified Downloads item"
            },
            install = {
                assertEquals("verified Downloads item", it)
                calls += "install"
            },
        )

        assertEquals(listOf("export-start", "export-verified", "install"), calls)
    }

    @Test
    fun failedExportPreventsInstallAttempt() {
        val calls = mutableListOf<String>()

        assertThrows(IllegalStateException::class.java) {
            ApkInstaller.exportBeforeInstall<String>(
                export = {
                    calls += "export"
                    throw IllegalStateException("export failed")
                },
                install = { calls += "install" },
            )
        }

        assertEquals(listOf("export"), calls)
    }
}
