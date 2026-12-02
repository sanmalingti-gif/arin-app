package com.arin

import android.os.Build
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.arin.builder.ApkExport
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ApkDownloadsExportTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun installedSignedApkIsPublishedAndVerifiedInDownloads() {
        val source = File(context.applicationInfo.sourceDir)
        val exported = ApkExport.export(context, source, "Arin Export Test")
        try {
            assertTrue(exported.displayName.matches(Regex("arin_export_test_\\d{8}_\\d{6}(?:_\\d+)?\\.apk")))
            assertTrue(exported.sizeBytes > 0L)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                context.contentResolver.query(
                    exported.uri,
                    arrayOf(
                        MediaStore.MediaColumns.DISPLAY_NAME,
                        MediaStore.MediaColumns.SIZE,
                        MediaStore.MediaColumns.IS_PENDING,
                    ),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    assertTrue(cursor.getString(0) == exported.displayName)
                    assertTrue(cursor.getLong(1) > 0L)
                    assertTrue(cursor.getInt(2) == 0)
                } ?: throw AssertionError("The exported APK couldn't be queried.")
            }
        } finally {
            runCatching { context.contentResolver.delete(exported.uri, null, null) }
        }
    }

    @Test
    fun invalidApkIsNotReportedAsSaved() {
        val invalid = File(context.cacheDir, "not-an-apk-${System.nanoTime()}.apk")
        invalid.writeText("not an APK")
        try {
            val result = runCatching { ApkExport.export(context, invalid, "Invalid") }
            assertTrue("An invalid APK was accepted.", result.isFailure)
        } finally {
            invalid.delete()
        }
    }
}
