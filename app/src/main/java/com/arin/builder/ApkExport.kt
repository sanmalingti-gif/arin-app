package com.arin.builder

import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A Downloads item that was published and then confirmed through the media provider. */
data class ExportedApk(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
)

/** A received APK plus its verified public Downloads copy. */
data class DownloadedApk(
    val sourceApk: File,
    val exportedApk: ExportedApk,
)

/**
 * Phone-side APK export. Android 10+ uses the Downloads collection so it works with scoped storage.
 * Older Android versions use the public Downloads directory, the legacy write permission, and a
 * media scan so the saved file is visible to other apps.
 */
object ApkExport {
    const val APK_MIME_TYPE = "application/vnd.android.package-archive"

    /**
     * Copies the exact source bytes to a collision-free filename, publishes the item and verifies
     * its name and non-zero size before returning.
     */
    @Synchronized
    fun export(context: Context, source: File, appName: String = appName(context, source)): ExportedApk {
        if (!source.isFile || !source.canRead()) {
            throw IOException("The signed APK source is missing or cannot be read.")
        }
        if (source.length() <= 0L) {
            throw IOException("The signed APK source is empty.")
        }

        val appContext = context.applicationContext
        val completionTime = System.currentTimeMillis()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            exportWithDownloadsProvider(appContext, source, appName, completionTime)
        } else {
            exportWithLegacyDownloads(appContext, source, appName, completionTime)
        }
    }

    /** App label from the APK manifest where available; the filename is a safe fallback. */
    @Suppress("DEPRECATION")
    fun appName(context: Context, apk: File): String {
        val label = runCatching {
            val info = context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
            val applicationInfo = info?.applicationInfo ?: return@runCatching null
            applicationInfo.sourceDir = apk.absolutePath
            applicationInfo.publicSourceDir = apk.absolutePath
            context.packageManager.getApplicationLabel(applicationInfo).toString()
        }.getOrNull()
        return label?.takeIf { it.isNotBlank() }
            ?: apk.nameWithoutExtension.ifBlank { "app" }
    }

    private fun exportWithDownloadsProvider(
        context: Context,
        source: File,
        appName: String,
        completionTime: Long,
    ): ExportedApk {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val existingNames = queryDisplayNames(resolver, collection)
        val displayName = ApkExportNames.uniqueFileName(appName, completionTime, existingNames)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, APK_MIME_TYPE)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val item = resolver.insert(collection, values)
            ?: throw IOException("Android couldn't create the APK item in Downloads.")
        try {
            val copiedBytes = resolver.openOutputStream(item, "w")?.use { output ->
                source.inputStream().use { input -> input.copyTo(output, COPY_BUFFER_SIZE) }
            } ?: throw IOException("Android couldn't open the Downloads item for writing.")
            if (copiedBytes <= 0L) throw IOException("The APK copy was empty.")

            val publish = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            if (resolver.update(item, publish, null, null) <= 0) {
                throw IOException("Android couldn't publish the APK in Downloads.")
            }

            return verifyItem(resolver, item, displayName)
        } catch (error: Exception) {
            runCatching { resolver.delete(item, null, null) }
            if (error is IOException) throw error
            throw IOException("Couldn't export the signed APK to Downloads: ${error.message ?: "unknown error"}", error)
        }
    }

    @Suppress("DEPRECATION")
    private fun exportWithLegacyDownloads(
        context: Context,
        source: File,
        appName: String,
        completionTime: Long,
    ): ExportedApk {
        if (context.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            throw IOException("Storage permission is needed to save the APK to Downloads on this Android version.")
        }

        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!downloads.exists() && !downloads.mkdirs()) {
            throw IOException("Couldn't create the public Downloads folder.")
        }
        if (!downloads.isDirectory || !downloads.canWrite()) {
            throw IOException("The public Downloads folder isn't writable.")
        }

        val existing = downloads.list()?.toSet()
            ?: throw IOException("Couldn't check existing filenames in Downloads.")
        val displayName = ApkExportNames.uniqueFileName(appName, completionTime, existing)
        val destination = File(downloads, displayName)
        if (!destination.createNewFile()) {
            throw IOException("The APK filename was already taken. Please try again.")
        }

        try {
            val copiedBytes = source.inputStream().use { input ->
                destination.outputStream().use { output -> input.copyTo(output, COPY_BUFFER_SIZE) }
            }
            if (copiedBytes <= 0L || destination.length() <= 0L) {
                throw IOException("The APK copy was empty.")
            }

            val scannedUri = scanAndWait(context, destination)
                ?: throw IOException("Android couldn't add the APK to Downloads.")
            return verifyItem(context.contentResolver, scannedUri, displayName)
        } catch (error: Exception) {
            destination.delete()
            if (error is IOException) throw error
            throw IOException("Couldn't export the signed APK to Downloads: ${error.message ?: "unknown error"}", error)
        }
    }

    private fun scanAndWait(context: Context, file: File): Uri? {
        val latch = CountDownLatch(1)
        var scanned: Uri? = null
        MediaScannerConnection.scanFile(
            context,
            arrayOf(file.absolutePath),
            arrayOf(APK_MIME_TYPE),
        ) { _, uri ->
            scanned = uri
            latch.countDown()
        }
        if (!latch.await(MEDIA_SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) return null
        return scanned
    }

    private fun queryDisplayNames(resolver: android.content.ContentResolver, collection: Uri): Set<String> {
        val names = HashSet<String>()
        resolver.query(
            collection,
            arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            val nameColumn = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
            if (nameColumn >= 0) {
                while (cursor.moveToNext()) {
                    cursor.getString(nameColumn)?.let(names::add)
                }
            }
        }
        return names
    }

    private fun verifyItem(
        resolver: android.content.ContentResolver,
        item: Uri,
        expectedName: String,
    ): ExportedApk {
        val projection = arrayOf(
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
        )
        resolver.query(item, projection, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val name = cursor.getStringOrNull(MediaStore.MediaColumns.DISPLAY_NAME)
                val size = cursor.getLongOrNull(MediaStore.MediaColumns.SIZE) ?: 0L
                if (name == expectedName && size > 0L) {
                    return ExportedApk(item, name, size)
                }
            }
        }
        throw IOException("The APK was copied, but Downloads verification failed.")
    }

    private fun Cursor.getStringOrNull(columnName: String): String? {
        val index = getColumnIndex(columnName)
        return if (index >= 0 && !isNull(index)) getString(index) else null
    }

    private fun Cursor.getLongOrNull(columnName: String): Long? {
        val index = getColumnIndex(columnName)
        return if (index >= 0 && !isNull(index)) getLong(index) else null
    }

    private const val COPY_BUFFER_SIZE = 64 * 1024
    private const val MEDIA_SCAN_TIMEOUT_SECONDS = 15L
}
