package com.arin.builder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ApkExportPipelineTest {
    @Test
    fun sanitizesNamesAndUsesTheRequiredTimestampShape() {
        val name = ApkExportNames.uniqueFileName("Castle / 🏰", 1_764_000_000_000L)
        assertTrue(name.matches(Regex("castle_\\d{8}_\\d{6}\\.apk")))
        assertEquals("my_app_v2_19700101_000000.apk", ApkExportNames.uniqueFileName("My App: v2", 0L))
    }

    @Test
    fun collisionGetsANewNameWithoutOverwritingTheExistingOne() {
        val existing = mutableSetOf("castle_19700101_000000.apk", "castle_19700101_000000_1.apk")
        val name = ApkExportNames.uniqueFileName("Castle", 0L) { it in existing }
        assertEquals("castle_19700101_000000_2.apk", name)
        assertTrue(existing.contains("castle_19700101_000000.apk"))
    }

    @Test
    fun exportCompletesBeforeInstallCallbackCanRun() {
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
        runCatching {
            ApkInstaller.exportBeforeInstall<String>(
                export = {
                    calls += "export"
                    error("Downloads export failed")
                },
                install = { calls += "install" },
            )
        }
        assertEquals(listOf("export"), calls)
    }
}
