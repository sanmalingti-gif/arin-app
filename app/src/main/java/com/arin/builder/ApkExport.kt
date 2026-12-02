package com.arin.builder

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.media.MediaScannerConnection
import java.io.File
import java.io.IOException

/** A verified APK in the phone's public Downloads collection. */
data class ExportedApk(
    val uri: Uri,
    val displayName: String,
    val size: Long,
)

/** An APK received by Arin and its separately verified public Downloads copy. */
data class DownloadedApk(
    val sourceApk: File,
    val exportedApk: ExportedApk,
)

object ApkExport {
    const val APK_MIME_TYPE = "application/vnd.android.package-archive"

    /**
     * Copies the actual APK bytes to public Downloads. On Android 10 and newer the write is made
     * through MediaStore.Downloads and remains pending until the complete copy is ready.
     */
    fun export(context: Context, source: File, appName: String = appName(context, source)): ExportedApk {
        if (!source.isFile || source.length() <= 0L) {
            throw IOException("The signed APK source is missing or empty.")
        }
        val appContext = context.applicationContext
        val completionTime = System.currentTimeMillis()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            exportModern(appContext, source, appName, completionTime)
        } else {
            exportLegacy(appContext, source, appName, completionTime)
        }
    }

    /** Uses the APK's displayed application name when Android can read it. */
    fun appName(context: Context, apk: File): String {
        val packageInfo = runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
        }.getOrNull()
        val applicationInfo = packageInfo?.applicationInfo
        if (applicationInfo != null) {
            applicationInfo.sourceDir = apk.absolutePath
            applicationInfo.publicSourceDir = apk.absolutePath
            val label = runCatching { applicationInfo.loadLabel(context.packageManager).toString() }.getOrNull()
            if (!label.isNullOrBlank()) return label
            packageInfo.packageName?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return apk.name.substringBeforeLast('.', apk.name).ifBlank { "app" }
    }

    private fun exportModern(context: Context, source: File, appName: String, completionTime: Long): ExportedApk {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val displayName = ApkExportNames.displayName(appName, completionTime, existingDownloadNames(context))
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, APK_MIME_TYPE)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values)
            ?: throw IOException("Android could not create an APK entry in Downloads.")

        try {
            resolver.openOutputStream(uri, "w")?.use { output ->
                source.inputStream().use { input -> input.copyTo(output, COPY_BUFFER_SIZE) }
                output.flush()
            } ?: throw IOException("Android could not open the Downloads entry for writing.")

            val publish = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            if (resolver.update(uri, publish, null, null) <= 0) {
                throw IOException("Android could not publish the completed APK in Downloads.")
            }
            return verify(context, uri, displayName)
        } catch (error: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            if (error is IOException) throw error
            throw IOException("Could not save the APK to Downloads: ${error.message ?: error.javaClass.simpleName}", error)
        }
    }

    /**
     * API 26–28 do not have MediaStore.Downloads. Use the legacy public files collection, which
     * remains visible to the system installer and other apps. The manifest already limits legacy
     * storage permission to these Android versions.
     */
    @Suppress("DEPRECATION")
    private fun exportLegacy(context: Context, source: File, appName: String, completionTime: Long): ExportedApk {
        val resolver = context.contentResolver
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        val directory = downloads.absolutePath
        val existing = existingLegacyDownloadNames(context, directory)
        val displayName = ApkExportNames.displayName(appName, completionTime, existing)
        val destination = File(downloads, displayName)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DATA, destination.absolutePath)
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, APK_MIME_TYPE)
        }
        val uri = resolver.insert(MediaStore.Files.getContentUri("external"), values)
            ?: throw IOException("Android could not create an APK entry in Downloads. Check storage access for Arin.")

        try {
            resolver.openOutputStream(uri, "w")?.use { output ->
                source.inputStream().use { input -> input.copyTo(output, COPY_BUFFER_SIZE) }
                output.flush()
            } ?: throw IOException("Android could not open the Downloads entry for writing.")

            // Ensure API 26–28 media providers notice the new public file; keep using the verified
            // MediaStore URI for Install and Share rather than exposing a raw file URI.
            runCatching {
                MediaScannerConnection.scanFile(context, arrayOf(destination.absolutePath), arrayOf(APK_MIME_TYPE), null)
            }
            return verify(context, uri, displayName)
        } catch (error: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            runCatching { if (destination.exists() && destination.length() == 0L) destination.delete() }
            if (error is IOException) throw error
            throw IOException("Could not save the APK to Downloads: ${error.message ?: error.javaClass.simpleName}", error)
        }
    }

    private fun existingDownloadNames(context: Context): Set<String> {
        val names = linkedSetOf<String>()
        val projection = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME)
        runCatching {
            context.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                projection,
                "${MediaStore.MediaColumns.RELATIVE_PATH}=?",
                arrayOf(Environment.DIRECTORY_DOWNLOADS + "/"),
                null,
            )?.use { cursor ->
                val index = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                if (index >= 0) while (cursor.moveToNext()) names += cursor.getString(index)
            }
        }
        return names
    }

    @Suppress("DEPRECATION")
    private fun existingLegacyDownloadNames(context: Context, directory: String): Set<String> {
        val names = linkedSetOf<String>()
        runCatching {
            context.contentResolver.query(
                MediaStore.Files.getContentUri("external"),
                arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                "${MediaStore.MediaColumns.DATA} LIKE ?",
                arrayOf("$directory/%"),
                null,
            )?.use { cursor ->
                val index = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                if (index >= 0) while (cursor.moveToNext()) names += cursor.getString(index)
            }
        }
        return names
    }

    /** A successful copy is not reported until its exact name and non-zero size are read back. */
    private fun verify(context: Context, uri: Uri, expectedName: String): ExportedApk {
        val projection = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE)
        context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) throw IOException("The APK was copied, but its Downloads entry could not be verified.")
            val nameIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
            val sizeIndex = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
            if (nameIndex < 0 || sizeIndex < 0) {
                throw IOException("The APK was copied, but Android did not return its name and size for verification.")
            }
            val actualName = cursor.getString(nameIndex)
            val size = cursor.getLong(sizeIndex)
            if (actualName != expectedName || size <= 0L) {
                throw IOException("The APK was copied, but its Downloads entry failed name or size verification.")
            }
            return ExportedApk(uri, actualName, size)
        }
        throw IOException("The APK was copied, but Android could not verify its Downloads entry.")
    }

    private const val COPY_BUFFER_SIZE = 64 * 1024
}
