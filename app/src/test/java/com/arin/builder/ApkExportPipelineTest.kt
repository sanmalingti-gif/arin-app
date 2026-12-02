package com.arin.builder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

class ApkExportPipelineTest {
    @Test
    fun copiesPublishesAndVerifiesBeforeReturning() {
        val source = temporaryApk()
        val backend = FakeBackend()
        try {
            val result = ApkExportPipeline.export(source, "Castle", 1_797_000_000_000L, backend)
            assertEquals(source.readBytes().toList(), backend.savedBytes.toList())
            assertTrue(backend.published)
            assertTrue(backend.verified)
            assertEquals(source.length(), result.sizeBytes)
            assertEquals(result.displayName, backend.verifiedName)
        } finally {
            source.delete()
        }
    }

    @Test
    fun picksAnotherNameWhenTheTimestampedNameAlreadyExists() {
        val source = temporaryApk()
        val backend = FakeBackend()
        val first = ApkExportNames.fileName("Castle", 1_797_000_000_000L)
        backend.names += first
        try {
            val result = ApkExportPipeline.export(source, "Castle", 1_797_000_000_000L, backend)
            assertEquals(ApkExportNames.fileName("Castle", 1_797_000_000_000L, 1), result.displayName)
        } finally {
            source.delete()
        }
    }

    @Test
    fun removesIncompleteTargetWhenCopyOrVerificationFails() {
        val source = temporaryApk()
        val backend = FakeBackend().apply { failVerification = true }
        try {
            assertThrows(IOException::class.java) {
                ApkExportPipeline.export(source, "Castle", 1_797_000_000_000L, backend)
            }
            assertTrue(backend.deleted)
        } finally {
            source.delete()
        }
    }

    @Test
    fun doesNotAttemptInstallationUntilExportReturns() {
        val events = mutableListOf<String>()
        ApkInstaller.exportBeforeInstall(
            export = {
                events += "export"
                "verified-downloads-item"
            },
            install = {
                assertEquals("verified-downloads-item", it)
                events += "install"
            },
        )
        assertEquals(listOf("export", "install"), events)
    }

    private fun temporaryApk(): File =
        File.createTempFile("arin-export-test-", ".apk").apply {
            writeBytes(ByteArray(4096) { (it % 251).toByte() })
        }

    private class FakeBackend : ApkExportBackend<String, String> {
        val names = mutableSetOf<String>()
        var savedBytes = byteArrayOf()
        var published = false
        var verified = false
        var verifiedName = ""
        var deleted = false
        var failVerification = false

        override fun existingNames(): Set<String> = names.toSet()

        override fun create(displayName: String): String {
            names += displayName
            return displayName
        }

        override fun copy(source: File, target: String) {
            savedBytes = source.readBytes()
        }

        override fun publish(target: String) {
            published = true
        }

        override fun verify(target: String, expectedDisplayName: String): Long {
            verifiedName = expectedDisplayName
            if (failVerification) throw IOException("verification failed")
            verified = true
            return savedBytes.size.toLong()
        }

        override fun uri(target: String): String = "verified:$target"

        override fun delete(target: String) {
            deleted = true
            names.remove(target)
            savedBytes = byteArrayOf()
        }
    }
}
