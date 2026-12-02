package com.arin

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.arin.builder.ApkExport
import com.arin.builder.ApkExportNames
import com.arin.builder.ApkInstaller
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException

@RunWith(AndroidJUnit4::class)
class ApkExportTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun exportsBytesAndVerifiesThePublishedDownloadsItem() {
        val source = File(context.cacheDir, "export-test-source.apk")
        val bytes = ByteArray(4096) { (it % 251).toByte() }
        source.writeBytes(bytes)
        var exported: com.arin.builder.ExportedApk? = null
        try {
            exported = ApkExport.export(context, source, "Export test app")
            assertTrue(exported.displayName.startsWith("export_test_app_"))
            assertTrue(exported.displayName.endsWith(".apk"))
            assertTrue(exported.size > 0)
            val actual = context.contentResolver.openInputStream(exported.uri)!!.use { it.readBytes() }
            assertEquals(bytes.toList(), actual.toList())
        } finally {
            exported?.let { runCatching { context.contentResolver.delete(it.uri, null, null) } }
            source.delete()
        }
    }

    @Test
    fun exportCompletesBeforeAnInstallAttempt() {
        val events = mutableListOf<String>()
        ApkInstaller.exportBeforeInstall(
            export = { events += "export"; "verified-downloads-item" },
            install = { value ->
                assertEquals("verified-downloads-item", value)
                events += "install"
            },
        )
        assertEquals(listOf("export", "install"), events)
    }

    @Test
    fun exportFailureIsHonestAndDoesNotReachInstallation() {
        var installAttempted = false
        try {
            ApkInstaller.exportBeforeInstall(
                export = { throw IOException("verification failed") },
                install = { installAttempted = true },
            )
        } catch (_: IOException) {
        }
        assertTrue(!installAttempted)
    }

    @Test
    fun sameSecondNameCollisionGetsANewName() {
        val time = System.currentTimeMillis()
        val first = ApkExportNames.displayName("collision-test", time, emptySet())
        val second = ApkExportNames.displayName("collision-test", time, setOf(first))
        assertTrue(first != second)
    }
}
