package com.arin.builder

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A verified APK in the phone's public Downloads collection. */
data class ExportedApk(
    val uri: Uri,
    val displayName: String,
    val size: Long,
)

/** The received APK and its verified public Downloads copy. */
data class DownloadedApk(
    val sourceApk: File,
    val exportedApk: ExportedApk,
)

/**
 * Phone-side APK export. On Android 10 and newer, writes through MediaStore and publishes only
 * after the byte copy is complete. Older Android versions use the public Downloads directory and
 * ask MediaScanner to index the completed file.
 */
object ApkExport {
    const val APK_MIME_TYPE = "application/vnd.android.package-archive"

    private val exportLock = Any()

    fun appName(context: Context, apk: File): String {
        val packageManager = context.packageManager
        val archiveInfo = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                packageManager.getPackageArchiveInfo(apk.absolutePath, android.content.pm.PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
            }
        }.getOrNull()
        val applicationInfo = archiveInfo?.applicationInfo ?: return apk.nameWithoutExtension.ifBlank { "app" }
        applicationInfo.sourceDir = apk.absolutePath
        applicationInfo.publicSourceDir = apk.absolutePath
        return runCatching { packageManager.getApplicationLabel(applicationInfo).toString() }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: apk.nameWithoutExtension.ifBlank { "app" }
    }

    fun export(context: Context, apk: File, appName: String = appName(context, apk)): ExportedApk {
        if (!apk.isFile || apk.length() <= 0L) {
            throw IOException("The signed APK is missing or empty; nothing was saved to Downloads.")
        }
        return synchronized(exportLock) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                exportWithMediaStore(context, apk, appName)
            } else {
                exportForLegacyAndroid(context, apk, appName)
            }
        }
    }

    private fun exportWithMediaStore(context: Context, source: File, appName: String): ExportedApk {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val existingNames = queryNames(resolver, collection)
        val displayName = ApkExportNames.fileName(appName, System.currentTimeMillis(), existingNames)

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, APK_MIME_TYPE)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values)
            ?: throw IOException("Android couldn't create the APK in Downloads.")

        try {
            resolver.openOutputStream(uri, "w")?.use { output ->
                source.inputStream().use { input -> input.copyTo(output, BUFFER_SIZE) }
            } ?: throw IOException("Android couldn't open the new Downloads item for writing.")

            val published = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            if (resolver.update(uri, published, null, null) != 1) {
                throw IOException("Android couldn't publish the APK in Downloads.")
            }

            val verified = queryItem(resolver, uri)
            if (verified.first != displayName || verified.second <= 0L) {
                throw IOException("The APK was copied, but Downloads could not verify its exact name and size.")
            }
            return ExportedApk(uri, verified.first, verified.second)
        } catch (error: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            if (error is IOException) throw error
            throw IOException("Couldn't save the APK to Downloads: ${error.message ?: "unknown export error"}", error)
        }
    }

    @Suppress("DEPRECATION")
    private fun exportForLegacyAndroid(context: Context, source: File, appName: String): ExportedApk {
        val directory = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!directory.exists() && !directory.mkdirs()) {
            throw IOException("Couldn't create the phone's public Downloads folder.")
        }
        if (!directory.isDirectory || !directory.canWrite()) {
            throw IOException("Arin doesn't have permission to save APKs to public Downloads on this Android version.")
        }

        val existingNames = directory.list()?.toSet().orEmpty()
        val displayName = ApkExportNames.fileName(appName, System.currentTimeMillis(), existingNames)
        val destination = File(directory, displayName)
        if (!destination.createNewFile()) {
            throw IOException("Couldn't reserve a unique APK name in Downloads.")
        }

        try {
            source.inputStream().use { input ->
                destination.outputStream().use { output -> input.copyTo(output, BUFFER_SIZE) }
            }
            if (destination.name != displayName || destination.length() <= 0L) {
                throw IOException("The APK was copied, but its Downloads file couldn't be verified.")
            }

            val scannedUri = scanFile(destination)
            val uri = scannedUri ?: runCatching {
                FileProvider.getUriForFile(context, "${context.packageName}.files", destination)
            }.getOrElse {
                throw IOException("The APK file exists, but Android couldn't make it available to Install or Share.", it)
            }

            if (scannedUri != null) {
                val verified = runCatching { queryItem(context.contentResolver, scannedUri) }.getOrNull()
                if (verified != null && (verified.first != displayName || verified.second <= 0L)) {
                    throw IOException("The APK was copied, but Downloads could not verify its exact name and size.")
                }
            }
            return ExportedApk(uri, displayName, destination.length())
        } catch (error: Exception) {
            runCatching { destination.delete() }
            if (error is IOException) throw error
            throw IOException("Couldn't save the APK to Downloads: ${error.message ?: "unknown export error"}", error)
        }
    }

    private fun scanFile(file: File): Uri? {
        val latch = CountDownLatch(1)
        var result: Uri? = null
        MediaScannerConnection.scanFile(
            file.contextlessPath(),
            arrayOf(file.absolutePath),
            arrayOf(APK_MIME_TYPE),
        ) { _, uri ->
            result = uri
            latch.countDown()
        }
        latch.await(SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        return result
    }

    private fun File.contextlessPath(): android.content.Context? = null

    private fun queryNames(resolver: android.content.ContentResolver, collection: Uri): Set<String> {
        val result = mutableSetOf<String>()
        resolver.query(
            collection,
            arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            val nameColumn = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
            if (nameColumn >= 0) while (cursor.moveToNext()) result += cursor.getString(nameColumn).orEmpty()
        }
        return result
    }

    private fun queryItem(resolver: android.content.ContentResolver, uri: Uri): Pair<String, Long> {
        resolver.query(
            uri,
            arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val name = cursor.stringValue(MediaStore.MediaColumns.DISPLAY_NAME)
                val size = cursor.longValue(MediaStore.MediaColumns.SIZE)
                return name to size
            }
        }
        throw IOException("Android couldn't find the exported APK in Downloads.")
    }

    private fun Cursor.stringValue(column: String): String {
        val index = getColumnIndex(column)
        return if (index >= 0 && !isNull(index)) getString(index).orEmpty() else ""
    }

    private fun Cursor.longValue(column: String): Long {
        val index = getColumnIndex(column)
        return if (index >= 0 && !isNull(index)) getLong(index) else 0L
    }

    private const val BUFFER_SIZE = 64 * 1024
    private const val SCAN_TIMEOUT_SECONDS = 15L
}
