package com.arin.builder

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ApkExportTest {
    @Test
    fun filenameIsSafeAndUsesTheCompletionTime() {
        assertEquals(
            "castle_app_20261202_151600.apk",
            ApkExport.fileName("Castle App", 1_796_216_160_000L),
        )
    }

    @Test
    fun filenameFallsBackForBlankAppName() {
        assertEquals("app_19700101_000000.apk", ApkExport.fileName(" !!! ", 0L))
    }

    @Test
    fun collisionAddsSuffixWithoutOverwriting() {
        val source = tempApk()
        val backend = FakeBackend().apply { existingNames += "castle_20261202_151600.apk" }

        val result = ApkExport.exportWithBackend(source, "Castle", 1_796_216_160_000L, backend)

        assertEquals("castle_20261202_151600_1.apk", result.displayName)
        assertEquals(1, backend.copyCount)
        assertTrue(backend.bytes.contentEquals(source.readBytes()))
    }

    @Test
    fun copyPublishesAndVerifiesBeforeReturning() {
        val source = tempApk()
        val backend = FakeBackend()

        val result = ApkExport.exportWithBackend(source, "Castle", 1_796_216_160_000L, backend)

        assertEquals(listOf("begin", "copy", "publish", "verify"), backend.stages)
        assertEquals("castle_20261202_151600.apk", result.displayName)
        assertTrue(result.sizeBytes > 0L)
    }

    @Test
    fun failedCopyCleansUpAndDoesNotPublish() {
        val source = tempApk()
        val backend = FakeBackend().apply { failCopy = true }

        assertThrows(IllegalStateException::class.java) {
            ApkExport.exportWithBackend(source, "Castle", 1_796_216_160_000L, backend)
        }

        assertTrue(backend.deleted)
        assertFalse(backend.stages.contains("publish"))
    }

    @Test
    fun failedVerificationCleansUpInsteadOfReportingSaved() {
        val source = tempApk()
        val backend = FakeBackend().apply { verifiedSize = 0L }

        assertThrows(IllegalStateException::class.java) {
            ApkExport.exportWithBackend(source, "Castle", 1_796_216_160_000L, backend)
        }

        assertTrue(backend.deleted)
    }

    @Test
    fun exportCompletesBeforeInstallIsAttempted() {
        val order = mutableListOf<String>()

        ApkInstaller.exportBeforeInstall(
            export = {
                order += "export"
                "verified"
            },
            install = {
                assertEquals("verified", it)
                order += "install"
            },
        )

        assertEquals(listOf("export", "install"), order)
    }

    private fun tempApk(): File = File.createTempFile("arin-apk-test", ".apk").apply {
        writeBytes(byteArrayOf(80, 75, 3, 4, 1, 2, 3, 4))
        deleteOnExit()
    }

    private class FakeBackend : ApkExportBackend {
        val existingNames = mutableSetOf<String>()
        val stages = mutableListOf<String>()
        var bytes = ByteArray(0)
        var copyCount = 0
        var deleted = false
        var failCopy = false
        var verifiedSize = 8L
        private val uri = Uri.parse("content://test/downloads/apk")

        override fun exists(displayName: String): Boolean = displayName in existingNames

        override fun begin(displayName: String): Uri {
            stages += "begin"
            existingNames += displayName
            return uri
        }

        override fun copy(source: File, destination: Uri) {
            stages += "copy"
            copyCount++
            if (failCopy) throw IllegalStateException("copy failed")
            bytes = source.readBytes()
        }

        override fun publish(uri: Uri) {
            stages += "publish"
        }

        override fun verify(uri: Uri, expectedName: String): Long {
            stages += "verify"
            return verifiedSize
        }

        override fun delete(uri: Uri) {
            deleted = true
        }
    }
}
