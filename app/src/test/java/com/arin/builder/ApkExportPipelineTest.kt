package com.arin.builder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ApkExportPipelineTest {
    @Test fun generatedNameIsSafeAndUsesTheSpecifiedTimestamp() {
        assertEquals(
            "castle_20261202_151605.apk",
            ApkExportNames.fileName("Castle!", 1_796_215_?),
        )
    }

    @Test fun generatedNameSanitizesUnsafeCharactersAndHasFallback() {
        assertEquals("my_cool_app_20261202_151605.apk", ApkExportNames.fileName(" My Cool App ", timestamp()))
        assertEquals("app_20261202_151605.apk", ApkExportNames.fileName("🔥", timestamp()))
    }

    @Test fun sameSecondCollisionGetsAnotherNameWithoutReplacingExistingItem() {
        val existing = mutableSetOf("castle_20261202_151605.apk")
        val name = ApkExportNames.uniqueFileName("Castle", timestamp()) { existing.contains(it) }
        assertEquals("castle_20261202_151605_1.apk", name)
        assertTrue(existing.contains("castle_20261202_151605.apk"))
    }

    @Test fun exportCopiesThenPublishesThenVerifies() {
        val events = mutableListOf<String>()
        val result = ApkExport.exportTransaction(
            create = { events += "create"; "item" },
            copy = { events += "copy:$it" },
            publish = { events += "publish:$it" },
            verify = { events += "verify:$it"; "verified" },
            cleanup = { events += "cleanup:$it" },
        )
        assertEquals("verified", result)
        assertEquals(listOf("create", "copy:item", "publish:item", "verify:item"), events)
    }

    @Test fun copyFailureCleansUpAndNeverPublishesOrVerifies() {
        val events = mutableListOf<String>()
        assertThrows(IllegalStateException::class.java) {
            ApkExport.exportTransaction(
                create = { "item" },
                copy = { throw IllegalStateException("copy failed") },
                publish = { events += "publish" },
                verify = { events += "verify"; "bad" },
                cleanup = { events += "cleanup" },
            )
        }
        assertEquals(listOf("cleanup"), events)
    }

    @Test fun publishFailureCleansUpAndNeverVerifies() {
        val events = mutableListOf<String>()
        assertThrows(IllegalStateException::class.java) {
            ApkExport.exportTransaction(
                create = { "item" },
                copy = { events += "copy" },
                publish = { throw IllegalStateException("publish failed") },
                verify = { events += "verify"; "bad" },
                cleanup = { events += "cleanup" },
            )
        }
        assertEquals(listOf("copy", "cleanup"), events)
    }

    @Test fun verificationFailureCleansUp() {
        var cleaned = false
        assertThrows(IllegalStateException::class.java) {
            ApkExport.exportTransaction(
                create = { "item" },
                copy = {},
                publish = {},
                verify = { throw IllegalStateException("verification failed") },
                cleanup = { cleaned = true },
            )
        }
        assertTrue(cleaned)
    }

    @Test fun exportCompletesBeforeInstallCanBeAttempted() {
        val events = mutableListOf<String>()
        ApkInstaller.exportBeforeInstall(
            export = { events += "export"; "verified APK" },
            install = { events += "install:$it" },
        )
        assertEquals(listOf("export", "install:verified APK"), events)
    }

    @Test fun exportFailurePreventsInstallAttempt() {
        var installAttempted = false
        assertThrows(IllegalStateException::class.java) {
            ApkInstaller.exportBeforeInstall(
                export = { throw IllegalStateException("export failed") },
                install = { installAttempted = true },
            )
        }
        assertFalse(installAttempted)
    }

    private fun timestamp(): Long = java.text.SimpleDateFormat(
        "yyyyMMdd_HHmmss",
        java.util.Locale.US,
    ).parse("20261202_151605")!!.time
}
