package com.arin

import android.os.Build
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.arin.builder.ApkExport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.util.Locale

@RunWith(AndroidJUnit4::class)
class ApkExportTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun exportsSignedApkToDownloadsAndVerifiesPublishedItem() {
        assumeTrue("MediaStore Downloads export requires Android 10 or newer", Build.VERSION.SDK_INT >= 29)
        val source = java.io.File(context.applicationInfo.sourceDir)
        val exported = ApkExport.export(context, source, "Arin export test")

        try {
            assertTrue(exported.displayName.startsWith("arin_export_test_"))
            assertTrue(exported.displayName.endsWith(".apk"))
            assertTrue(exported.size > 0L)

            context.contentResolver.query(
                exported.uri,
                arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE),
                null,
                null,
                null,
            )!!.use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(exported.displayName, cursor.getString(0))
                assertTrue(cursor.getLong(1) > 0L)
            }
        } finally {
            context.contentResolver.delete(exported.uri, null, null)
        }
    }

    @Test
    fun missingSourceFailsWithoutClaimingItWasSaved() {
        val missing = java.io.File(context.cacheDir, "missing-signed-apk-${System.nanoTime()}.apk")
        try {
            ApkExport.export(context, missing, "Failure test")
            throw AssertionError("An absent APK must not be reported as exported.")
        } catch (_: IOException) {
            assertTrue(!missing.exists())
        }
    }
}
