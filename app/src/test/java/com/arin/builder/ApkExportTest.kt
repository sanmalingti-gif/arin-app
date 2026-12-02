package com.arin.builder

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ApkExportTest {
    @Test
    fun filenameIsSafeAndContainsCompletionTimestamp() {
        assertEquals("castle_20261202_151600.apk", ApkExport.displayName("Castle!", 1_არწ))
    }

    @Test
    fun collisionGetsANewNameWithoutReplacingTheOriginal() {
        val used = mutableSetOf("castle_20261202_151600.apk")
        var collision = 0
        var name = ApkExport.displayName("Castle", 1_802_? , collision)
        while (name in used) {
            collision++
            name = ApkExport.displayName("Castle", 1_802_? , collision)
        }
        assertEquals("castle_20261202_151600_1.apk", name)
    }

    @Test
    fun unsafeNamesUseAReadableFallback() {
        assertEquals("my_cool_app", ApkExport.sanitizeAppName(" My Cool App "))
        assertEquals("app", ApkExport.sanitizeAppName("///"))
    }

    @Test
    fun exportCopiesPublishesAndVerifiesInOrder() {
        val backend = FakeBackend()
        val result = exportTransaction(backend, File("signed.apk"), "castle_20261202_151600.apk")
        assertEquals(listOf("create", "copy", "publish", "verify"), backend.events)
        assertEquals(245L, result.size)
        assertEquals("verified-item", result.uri)
        assertFalse(backend.deleted)
    }

    @Test
    fun exportDeletesIncompleteEntryWhenCopyFails() {
        val backend = FakeBackend(failAt = "copy")
        assertThrows(IllegalStateException::class.java) {
            exportTransaction(backend, File("signed.apk"), "castle_20261202_151600.apk")
        }
        assertTrue(backend.deleted)
    }

    @Test
    fun exportDeletesItemWhenVerificationFails() {
        val backend = FakeBackend(verificationResult = null)
        assertThrows(IllegalStateException::class.java) {
            exportTransaction(backend, File("signed.apk"), "castle_20261202_151600.apk")
        }
        assertTrue(backend.deleted)
    }

    @Test
    fun installCallbackCannotRunUntilExportHasCompleted() {
        val events = mutableListOf<String>()
        ApkInstaller.exportBeforeInstall(
            export = { events += "export"; "verified-downloads-apk" },
            install = { events += "install:$it" },
        )
        assertEquals(listOf("export", "install:verified-downloads-apk"), events)
    }

    @Test
    fun failedExportNeverCallsInstallCallback() {
        val events = mutableListOf<String>()
        assertThrows(IllegalStateException::class.java) {
            ApkInstaller.exportBeforeInstall<String>(
                export = { events += "export"; throw IllegalStateException("offline") },
                install = { events += "install:$it" },
            )
        }
        assertEquals(listOf("export"), events)
    }

    private class FakeBackend(
        private val failAt: String? = null,
        private val verificationResult: VerifiedExportItem? = VerifiedExportItem("verified-item", 245L),
    ) : ApkExportBackend {
        val events = mutableListOf<String>()
        var deleted = false

        override fun nameExists(displayName: String): Boolean = false

        override fun create(displayName: String): String {
            events += "create"
            return "temporary-item"
        }

        override fun copy(source: File, item: String) {
            events += "copy"
            if (failAt == "copy") throw IllegalStateException("copy failed")
        }

        override fun publish(item: String) {
            events += "publish"
            if (failAt == "publish") throw IllegalStateException("publish failed")
        }

        override fun verify(item: String, expectedName: String): VerifiedExportItem? {
            events += "verify"
            if (failAt == "verify") return null
            return verificationResult
        }

        override fun delete(item: String) {
            deleted = true
            events += "delete"
        }
    }
}
