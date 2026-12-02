package com.arin.builder

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A phone-side APK export that has been checked after it was written. */
data class ExportedApk(
    val uri: Uri,
    val displayName: String,
    val size: Long,
)

/** The received APK and its verified copy in the phone's public Downloads. */
data class DownloadedApk(
    val sourceApk: File,
    val exportedApk: ExportedApk,
)

/**
 * Writes the actual signed APK source to the phone's public Downloads and verifies the resulting
 * media item before returning it. It deliberately does not use host-side storage or ADB.
 */
object ApkExport {
    const val APK_MIME_TYPE = "application/vnd.android.package-archive"
    private const val BUFFER_SIZE = 64 * 1024
    private val exportLock = Any()

    fun appName(context: Context, apk: File): String {
        val archiveLabel = runCatching {
            @Suppress("DEPRECATION")
            val info = context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
            val appInfo = info?.applicationInfo ?: return@runCatching null
            appInfo.sourceDir = apk.absolutePath
            appInfo.publicSourceDir = apk.absolutePath
            context.packageManager.getApplicationLabel(appInfo).toString()
        }.getOrNull()?.takeIf { it.isNotBlank() }

        if (archiveLabel != null) return archiveLabel

        val sourceName = apk.nameWithoutExtension
            .replace(Regex("^[0-9a-fA-F-]{20,}-"), "")
            .takeIf { it.isNotBlank() && !it.equals("received", ignoreCase = true) }
        if (sourceName != null) return sourceName

        return runCatching {
            context.packageManager.getApplicationLabel(
                context.packageManager.getApplicationInfo(context.packageName, 0),
            ).toString()
        }.getOrDefault("app")
    }

    /**
     * Copies [apk] to public Downloads. Callers must pass the actual signed APK, not an unsigned
     * build intermediate. The returned URI is available only after an exact-name, non-empty check.
     */
    fun export(context: Context, apk: File, appName: String = appName(context, apk)): ExportedApk {
        if (!apk.isFile || apk.length() <= 0L) {
            throw IOException("The signed APK source is missing or empty; nothing was saved to Downloads.")
        }

        return synchronized(exportLock) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                exportMediaStore(context, apk, appName)
            } else {
                exportLegacy(context, apk, appName)
            }
        }
    }

    private fun exportMediaStore(context: Context, source: File, appName: String): ExportedApk {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val displayName = ApkExportNames.uniqueName(appName, System.currentTimeMillis()) { name ->
            hasDisplayName(resolver, collection, name)
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, APK_MIME_TYPE)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val uri = resolver.insert(collection, values)
            ?: throw IOException("Android could not create an APK item in Downloads.")

        try {
            resolver.openOutputStream(uri, "w")?.use { output ->
                source.inputStream().use { input -> input.copyTo(output, BUFFER_SIZE) }
            } ?: throw IOException("Android could not open the APK item in Downloads.")

            val publish = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            if (resolver.update(uri, publish, null, null) != 1) {
                throw IOException("Android could not publish the APK in Downloads.")
            }

            return verify(resolver, uri, displayName)
        } catch (error: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            if (error is IOException) throw error
            throw IOException("The APK could not be exported to Downloads: ${error.message ?: "unknown error"}", error)
        }
    }

    private fun exportLegacy(context: Context, source: File, appName: String): ExportedApk {
        @Suppress("DEPRECATION")
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!downloads.exists() && !downloads.mkdirs()) {
            throw IOException("Couldn't create the phone's Downloads folder.")
        }

        val name = ApkExportNames.uniqueName(appName, System.currentTimeMillis()) {
            File(downloads, it).exists()
        }
        val destination = File(downloads, name)
        if (!destination.createNewFile()) {
            throw IOException("A file with the selected APK name already exists; try exporting again.")
        }

        try {
            source.inputStream().use { input ->
                destination.outputStream().use { output -> input.copyTo(output, BUFFER_SIZE) }
            }
            if (destination.length() <= 0L) {
                throw IOException("The exported APK is empty.")
            }

            val scannedUri = scanFile(context, destination)
            if (scannedUri != null) {
                val verified = verifyLegacyUri(context.contentResolver, scannedUri, name)
                if (verified != null) return verified
            }

            // Media scanning can be unavailable on older devices. The completed public file is
            // still queried and verified directly; no scanner failure is reported as a successful
            // media-store query.
            if (!destination.isFile || destination.name != name || destination.length() <= 0L) {
                throw IOException("The APK could not be verified in Downloads.")
            }
            val uri = runCatching {
                FileProvider.getUriForFile(context, "${context.packageName}.files", destination)
            }.getOrElse { Uri.fromFile(destination) }
            return ExportedApk(uri, name, destination.length())
        } catch (error: Exception) {
            runCatching { destination.delete() }
            if (error is IOException) throw error
            throw IOException("The APK could not be exported to Downloads: ${error.message ?: "unknown error"}", error)
        }
    }

    private fun scanFile(context: Context, file: File): Uri? {
        val latch = CountDownLatch(1)
        var result: Uri? = null
        runCatching {
            MediaScannerConnection.scanFile(
                context,
                arrayOf(file.absolutePath),
                arrayOf(APK_MIME_TYPE),
            ) { _, uri ->
                result = uri
                latch.countDown()
            }
        }.onFailure { latch.countDown() }
        latch.await(15, TimeUnit.SECONDS)
        return result
    }

    private fun verify(resolver: ContentResolver, uri: Uri, expectedName: String): ExportedApk {
        val projection = arrayOf(
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.IS_PENDING,
        )
        resolver.query(uri, projection, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val name = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME))
                val size = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE))
                val pendingIndex = cursor.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)
                val pending = pendingIndex >= 0 && cursor.getInt(pendingIndex) != 0
                if (name == expectedName && size > 0L && !pending) {
                    return ExportedApk(uri, name, size)
                }
            }
        }
        throw IOException("The APK was written, but Android could not verify its exact name and size in Downloads.")
    }

    private fun verifyLegacyUri(
        resolver: ContentResolver,
        uri: Uri,
        expectedName: String,
    ): ExportedApk? = runCatching {
        resolver.query(
            uri,
            arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE),
            null,
            null,
            null,
        )?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val name = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME))
            val size = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE))
            if (name == expectedName && size > 0L) ExportedApk(uri, name, size) else null
        }
    }.getOrNull()

    private fun hasDisplayName(resolver: ContentResolver, collection: Uri, name: String): Boolean {
        resolver.query(
            collection,
            arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
            arrayOf(name),
            null,
        )?.use { return it.moveToFirst() }
        return false
    }
}
