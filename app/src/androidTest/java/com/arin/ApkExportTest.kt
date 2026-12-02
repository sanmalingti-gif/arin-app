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
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ApkExportTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun mediaStoreCopyIsPublishedAndVerified() {
        assumeTrue("MediaStore Downloads requires Android 10+", Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
        val source = File(context.cacheDir, "export-test-${UUID.randomUUID()}.apk")
        val bytes = ByteArray(4_096) { (it % 251).toByte() }
        source.writeBytes(bytes)
        var exportedUri: android.net.Uri? = null
        try {
            val result = ApkExport.export(context, source, "Arin Export Test")
            exportedUri = result.uri
            assertTrue(result.displayName.startsWith("arin_export_test_"))
            assertTrue(result.displayName.endsWith(".apk"))
            assertTrue(result.sizeBytes > 0L)
            val actual = context.contentResolver.openInputStream(result.uri)!!.use { it.readBytes() }
            assertTrue(bytes.contentEquals(actual))
            context.contentResolver.query(
                result.uri,
                arrayOf(
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.SIZE,
                    MediaStore.MediaColumns.IS_PENDING,
                ),
                null,
                null,
                null,
            )!!.use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(
                    result.displayName,
                    cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)),
                )
                assertTrue(cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)) > 0L)
                assertEquals(0, cursor.getInt(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.IS_PENDING)))
            }
        } finally {
            exportedUri?.let { context.contentResolver.delete(it, null, null) }
            source.delete()
        }
    }

    @Test
    fun missingSourceFailsWithoutClaimingAnExport() {
        val missing = File(context.cacheDir, "missing-${UUID.randomUUID()}.apk")
        val error = runCatching { ApkExport.export(context, missing, "Missing App") }.exceptionOrNull()
        assertTrue("Missing source should fail honestly", error is java.io.IOException)
    }
}
