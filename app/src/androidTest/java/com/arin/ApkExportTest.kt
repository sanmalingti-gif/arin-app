package com.arin

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.arin.builder.ApkExport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ApkExportTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun exportsBytesAndVerifiesThePublishedDownloadsEntry() {
        val source = File(context.cacheDir, "apk-export-test-${System.nanoTime()}.apk")
        val bytes = ByteArray(4096) { (it % 251).toByte() }
        source.writeBytes(bytes)
        try {
            val saved = ApkExport.export(context, source, "Arin Export Test")
            assertTrue(saved.displayName.startsWith("arin_export_test_"))
            assertTrue(saved.displayName.endsWith(".apk"))
            assertEquals(bytes.size.toLong(), saved.size)
            context.contentResolver.openInputStream(saved.uri)!!.use { input ->
                assertTrue(input.readBytes().contentEquals(bytes))
            }
            context.contentResolver.delete(saved.uri, null, null)
        } finally {
            source.delete()
        }
    }

    @Test
    fun missingSourceFailsWithoutClaimingItWasSaved() {
        val missing = File(context.cacheDir, "missing-${System.nanoTime()}.apk")
        val error = runCatching { ApkExport.export(context, missing, "Missing") }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
    }

    @Test
    fun aSecondSameSecondExportUsesAnotherFilename() {
        val one = File(context.cacheDir, "apk-export-one-${System.nanoTime()}.apk")
        val two = File(context.cacheDir, "apk-export-two-${System.nanoTime()}.apk")
        one.writeBytes(ByteArray(32) { 1 })
        two.writeBytes(ByteArray(64) { 2 })
        var firstUri: android.net.Uri? = null
        var secondUri: android.net.Uri? = null
        try {
            val first = ApkExport.export(context, one, "Collision Test")
            firstUri = first.uri
            val second = ApkExport.export(context, two, "Collision Test")
            secondUri = second.uri
            assertTrue(first.displayName != second.displayName)
        } finally {
            firstUri?.let { context.contentResolver.delete(it, null, null) }
            secondUri?.let { context.contentResolver.delete(it, null, null) }
            one.delete()
            two.delete()
        }
    }
}
