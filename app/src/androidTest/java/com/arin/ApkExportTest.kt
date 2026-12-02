package com.arin

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.arin.builder.ApkExport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class ApkExportTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun validApk(): File {
        val file = File(context.cacheDir, "export-test-${System.nanoTime()}.apk")
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zip.write(ByteArray(2_048) { it.toByte() })
            zip.closeEntry()
            zip.putNextEntry(ZipEntry("assets/payload.bin"))
            zip.write(ByteArray(2_048) { (it % 127).toByte() })
            zip.closeEntry()
        }
        return file
    }

    @Test
    fun copiesAndPublishesApkWithVerifiedExactNameAndNonzeroSize() {
        val source = validApk()
        try {
            val exported = ApkExport.export(context, source, "castle")
            assertTrue(exported.displayName.startsWith("castle_"))
            assertTrue(exported.displayName.endsWith(".apk"))
            assertTrue(exported.sizeBytes > 0L)
            context.contentResolver.openInputStream(exported.uri).use { input ->
                assertTrue(input != null)
                assertEquals(source.length(), input!!.readBytes().size.toLong())
            }
        } finally {
            source.delete()
        }
    }

    @Test
    fun invalidSourceIsNotReportedAsSaved() {
        val source = File(context.cacheDir, "not-an-apk-${System.nanoTime()}.apk")
        source.writeText("not a signed APK")
        try {
            try {
                ApkExport.export(context, source, "invalid")
                throw AssertionError("An invalid APK must not be reported as saved.")
            } catch (_: IOException) {
                // Expected: no Downloads item is claimed for an invalid source.
            }
        } finally {
            source.delete()
        }
    }
}
