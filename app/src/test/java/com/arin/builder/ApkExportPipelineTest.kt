package com.arin.builder

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

class ApkExportPipelineTest {
    @Test fun nameUsesSafeAppNameAndCompletionTimestamp() {
        val name = ApkExportNames.fileName("Castle: Quest / 2", 1_796_236_560_000L)
        assertTrue(name.matches(Regex("castle_quest_2_\\d{8}_\\d{6}\\.apk")))
    }

    @Test fun sameSecondCollisionGetsDifferentNonOverwritingName() {
        val time = 1_796_236_560_000L
        val first = ApkExportNames.fileName("Castle", time)
        val second = ApkExportNames.fileName("Castle", time, 1)
        assertEquals("castle_${first.substringAfter("castle_").substringBefore(".apk")}.apk", first)
        assertTrue(first != second)
        assertTrue(second.endsWith("_1.apk"))
    }

    @Test fun blankAndUnsafeNamesRemainFilesystemSafe() {
        assertEquals("app", ApkExportNames.sanitizeAppName(" /// "))
        assertEquals("my_app", ApkExportNames.sanitizeAppName("My App"))
        assertFalse(ApkExportNames.fileName("../unsafe", 0L).contains("/"))
    }

    @Test fun copiesEveryByteFromTheApkSource() {
        val bytes = ByteArray(150_000) { (it % 251).toByte() }
        val output = ByteArrayOutputStream()
        val copied = ApkExport.copyForTest(ByteArrayInputStream(bytes), output)
        assertEquals(bytes.size.toLong(), copied)
        assertArrayEquals(bytes, output.toByteArray())
    }

    @Test fun copyFailureIsNotReportedAsSuccess() {
        val output = object : ByteArrayOutputStream() {
            override fun write(b: ByteArray, off: Int, len: Int) {
                throw IOException("disk full")
            }
        }
        assertThrows(IOException::class.java) {
            ApkExport.copyForTest(ByteArrayInputStream(byteArrayOf(1, 2, 3)), output)
        }
    }

    @Test fun exportFailurePreventsInstallAttempt() {
        var attemptedInstall = false
        assertThrows(IOException::class.java) {
            ApkInstaller.exportBeforeInstall(
                export = { throw IOException("Downloads unavailable") },
                install = { attemptedInstall = true },
            )
        }
        assertFalse(attemptedInstall)
    }

    @Test fun successfulExportPrecedesInstallAttempt() {
        val order = mutableListOf<String>()
        ApkInstaller.exportBeforeInstall(
            export = { order += "export"; "verified" },
            install = { order += "install:$it" },
        )
        assertEquals(listOf("export", "install:verified"), order)
    }
}
