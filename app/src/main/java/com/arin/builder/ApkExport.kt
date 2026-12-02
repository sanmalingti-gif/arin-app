package com.arin.builder

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A verified copy of an APK in the phone's public Downloads folder. */
data class ExportedApk(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
)

/** The received APK and its verified public Downloads copy. */
data class DownloadedApk(
    val sourceApk: File,
    val exportedApk: ExportedApk,
)

/**
 * Saves a signed APK on the phone, rather than on a build host.
 *
 * Android 10 and newer use a pending MediaStore Downloads item. Older Android versions use the
 * public Downloads directory and media scanning, with the legacy storage permission checked first.
 */
object ApkExport {
    const val APK_MIME_TYPE = "application/vnd.android.package-archive"

    private const val DOWNLOADS_RELATIVE_PATH = "Download/"
    private const val LEGACY_WRITE_PERMISSION = android.Manifest.permission.WRITE_EXTERNAL_STORAGE
    private const val SCAN_TIMEOUT_SECONDS = 30L

    private val exportLock = Any()

    /** Finds the APK's displayed app name, falling back to its source filename. */
    fun appName(context: Context, apk: File): String {
        val packageInfo = runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                context.packageManager.getPackageArchiveInfo(
                    apk.absolutePath,
                    android.content.pm.PackageManager.PackageInfoFlags.of(0L),
                )
            } else {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
            }
        }.getOrNull()

        val applicationInfo = packageInfo?.applicationInfo
        val archiveLabel = if (applicationInfo == null) {
            null
        } else {
            runCatching {
                applicationInfo.sourceDir = apk.absolutePath
                applicationInfo.publicSourceDir = apk.absolutePath
                context.packageManager.getApplicationLabel(applicationInfo).toString()
            }.getOrNull()
        }

        return archiveLabel
            ?.takeIf { it.isNotBlank() }
            ?: apk.nameWithoutExtension.ifBlank { "app" }
    }

    /**
     * Copies [apk] to public Downloads and returns only after the published item has been queried
     * and verified to have the expected name and a nonzero size.
     */
    fun export(context: Context, apk: File, appName: String = appName(context, apk)): ExportedApk {
        if (!apk.isFile || apk.length() <= 0L) {
            throw IOException("The signed APK source is missing or empty.")
        }

        synchronized(exportLock) {
            val displayName = ApkExportNames.uniqueName(
                appName = appName,
                completionTimeMillis = System.currentTimeMillis(),
                exists = { candidate -> itemExists(context, candidate) },
            )
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                exportWithMediaStore(context, apk, displayName)
            } else {
                exportLegacy(context, apk, displayName)
            }
        }
    }

    private fun exportWithMediaStore(context: Context, source: File, displayName: String): ExportedApk {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, APK_MIME_TYPE)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Android couldn't create an APK item in Downloads.")

        try {
            val output = resolver.openOutputStream(uri, "w")
                ?: throw IOException("Android couldn't open the new Downloads item for writing.")
            source.inputStream().buffered().use { input ->
                output.buffered().use { destination -> input.copyTo(destination, COPY_BUFFER_SIZE) }
            }

            val published = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            if (resolver.update(uri, published, null, null) != 1) {
                throw IOException("Android couldn't publish the APK in Downloads.")
            }

            return verifyMediaStoreItem(context, uri, displayName)
        } catch (error: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            if (error is IOException) throw error
            throw IOException("Couldn't save the APK to Downloads: ${error.message ?: "unknown error"}", error)
        }
    }

    private fun verifyMediaStoreItem(context: Context, uri: Uri, expectedName: String): ExportedApk {
        val columns = arrayOf(
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.IS_PENDING,
        )
        context.contentResolver.query(uri, columns, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) throw IOException("The saved APK could not be found in Downloads.")
            val name = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME))
            val size = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE))
            val pendingColumn = cursor.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)
            val pending = pendingColumn >= 0 && cursor.getInt(pendingColumn) != 0
            if (name != expectedName || size <= 0L || pending) {
                throw IOException("The APK in Downloads didn't pass its name, size, or publish check.")
            }
            return ExportedApk(uri, name, size)
        }
        throw IOException("Android couldn't verify the APK in Downloads.")
    }

    private fun exportLegacy(context: Context, source: File, displayName: String): ExportedApk {
        if (ContextCompat.checkSelfPermission(context, LEGACY_WRITE_PERMISSION) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            throw IOException("Storage access is needed to save an APK to Downloads on this Android version.")
        }

        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!downloads.exists() && !downloads.mkdirs()) {
            throw IOException("Couldn't create the phone's Downloads folder.")
        }
        if (!downloads.isDirectory) throw IOException("The phone's Downloads path isn't a folder.")

        val destination = File(downloads, displayName)
        if (!destination.createNewFile()) {
            throw IOException("A file with that name already exists in Downloads. Please try again.")
        }

        try {
            source.inputStream().buffered().use { input ->
                FileOutputStream(destination, false).buffered().use { output ->
                    input.copyTo(output, COPY_BUFFER_SIZE)
                }
            }
            if (destination.length() <= 0L) throw IOException("The exported APK is empty.")

            val scannedUri = scanFile(context, destination)
                ?: throw IOException("The APK was copied, but Android couldn't verify it in Downloads.")

            val verified = verifyScannedItem(context, scannedUri, displayName, destination.length())
            if (verified.sizeBytes <= 0L) throw IOException("The APK in Downloads is empty.")
            return verified
        } catch (error: Exception) {
            runCatching { destination.delete() }
            if (error is IOException) throw error
            throw IOException("Couldn't save the APK to Downloads: ${error.message ?: "unknown error"}", error)
        }
    }

    private fun scanFile(context: Context, file: File): Uri? {
        val latch = CountDownLatch(1)
        var result: Uri? = null
        MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf(APK_MIME_TYPE)) { _, uri ->
            result = uri
            latch.countDown()
        }
        if (!latch.await(SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) return null
        return result
    }

    private fun verifyScannedItem(
        context: Context,
        uri: Uri,
        expectedName: String,
        fallbackSize: Long,
    ): ExportedApk {
        val columns = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE)
        context.contentResolver.query(uri, columns, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val name = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME))
                val size = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE))
                if (name != expectedName || size <= 0L) {
                    throw IOException("The APK in Downloads didn't pass its name or size check.")
                }
                return ExportedApk(uri, name, size)
            }
        }
        throw IOException("Android couldn't verify the APK in Downloads (file size: $fallbackSize bytes).")
    }

    private fun itemExists(context: Context, displayName: String): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?"
            context.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.MediaColumns._ID),
                selection,
                arrayOf(displayName, DOWNLOADS_RELATIVE_PATH),
                null,
            )?.use { return it.moveToFirst() }
            return false
        }

        val file = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            displayName,
        )
        return file.exists()
    }

    private const val COPY_BUFFER_SIZE = 64 * 1024
}

/** APK filenames are generated separately so timestamping and collision handling are deterministic in tests. */
object ApkExportNames {
    private val timestampFormat = ThreadLocal.withInitial {
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
    }

    fun sanitizeAppName(value: String): String {
        val normalized = value.trim().lowercase(Locale.US)
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
            .take(64)
            .trim('_')
        return normalized.ifBlank { "app" }
    }

    fun fileName(appName: String, completionTimeMillis: Long): String {
        val timestamp = timestampFormat.get().format(Date(completionTimeMillis))
        return "${sanitizeAppName(appName)}_$timestamp.apk"
    }

    /**
     * Adds a numbered suffix only when the timestamped name already exists, never replacing an APK.
     * The first name keeps the requested `<app>_<timestamp>.apk` form.
     */
    fun uniqueName(appName: String, completionTimeMillis: Long, exists: (String) -> Boolean): String {
        val base = fileName(appName, completionTimeMillis)
        if (!exists(base)) return base

        val stem = base.removeSuffix(".apk")
        var suffix = 1
        while (true) {
            val candidate = "${stem}_$suffix.apk"
            if (!exists(candidate)) return candidate
            suffix++
        }
    }
}
