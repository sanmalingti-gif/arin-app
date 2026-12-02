package com.arin

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.arin.builder.ApkExport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException

@RunWith(AndroidJUnit4::class)
class ApkExportPipelineTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun signedInstalledApkIsCopiedAndVerifiedAndCollisionDoesNotOverwrite() {
        assumeTrue("MediaStore Downloads export is covered on Android 10 and newer", android.os.Build.VERSION.SDK_INT >= 29)
        val source = File(context.applicationInfo.sourceDir)
        val first = ApkExport.export(context, source, "Arin Test")
        val second = ApkExport.export(context, source, "Arin Test")
        try {
            assertEquals("arin_test", first.displayName.substringBeforeLast('_').substringBeforeLast('_'))
            assertTrue(first.displayName.endsWith(".apk"))
            assertTrue(first.sizeBytes > 0L)
            assertNotEquals(first.displayName, second.displayName)
            assertTrue(second.sizeBytes > 0L)

            context.contentResolver.openInputStream(first.uri)!!.use { saved ->
                source.inputStream().use { original ->
                    val savedBytes = saved.readBytes()
                    val originalBytes = original.readBytes()
                    assertTrue(savedBytes.contentEquals(originalBytes))
                }
            }
        } finally {
            context.contentResolver.delete(first.uri, null, null)
            context.contentResolver.delete(second.uri, null, null)
        }
    }

    @Test
    fun invalidApkIsRejectedBeforeAnyDownloadsItemIsReported() {
        val invalid = File(context.cacheDir, "not-an-apk-${System.nanoTime()}.apk")
        invalid.writeText("not an APK")
        try {
            try {
                ApkExport.export(context, invalid, "invalid")
                throw AssertionError("Invalid APK was reported as saved")
            } catch (_: IOException) {
                // Expected: no export is reported as successful.
            }
        } finally {
            invalid.delete()
        }
    }
}
