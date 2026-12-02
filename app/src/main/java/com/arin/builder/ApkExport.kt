package com.arin.builder

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.zip.ZipFile

/** A verified APK in the phone's public Downloads collection. */
data class ExportedApk(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
)

/** The APK received by Arin and its verified public Downloads copy. */
data class DownloadedApk(
    val sourceApk: File,
    val exportedApk: ExportedApk,
)

/**
 * Phone-side APK export. API 29+ uses the Downloads MediaStore collection and pending publication;
 * older Android versions use the public Downloads directory and media scanning.
 */
object ApkExport {
    const val APK_MIME_TYPE = "application/vnd.android.package-archive"

    private val exportLock = Any()

    fun appName(context: Context, apk: File): String {
        val fallback = apk.nameWithoutExtension.ifBlank { "app" }
        return runCatching {
            @Suppress("DEPRECATION")
            val info = context.packageManager.getPackageArchiveInfo(
                apk.absolutePath,
                PackageManager.GET_META_DATA,
            ) ?: return@runCatching fallback
            info.applicationInfo?.apply {
                sourceDir = apk.absolutePath
                publicSourceDir = apk.absolutePath
            }?.loadLabel(context.packageManager)?.toString()?.takeIf { it.isNotBlank() } ?: fallback
        }.getOrDefault(fallback)
    }

    /**
     * Copies [apk]'s actual bytes to public Downloads and returns only after the published item
     * has been queried and verified by exact display name and non-zero size.
     */
    fun export(context: Context, apk: File, appName: String = appName(context, apk)): ExportedApk {
        val source = apk.canonicalFile
        if (!source.isFile || source.length() <= 0L || !isApkContainer(source)) {
            throw IOException("The APK could not be exported because the source is missing, empty, or invalid.")
        }

        return synchronized(exportLock) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    exportWithMediaStore(context, source, appName)
                } else {
                    exportLegacy(context, source, appName)
                }
            } catch (error: Exception) {
                if (error is IOException) throw error
                throw IOException("Could not save the APK to Downloads: ${error.message ?: error.javaClass.simpleName}", error)
            }
        }
    }

    private fun exportWithMediaStore(context: Context, source: File, appName: String): ExportedApk {
        val resolver = context.contentResolver
        val now = System.currentTimeMillis()
        val baseName = ApkExportNames.sanitizeAppName(appName)
        var pendingUri: Uri? = null

        try {
            val displayName = (0..10_000)
                .asSequence()
                .map { ApkExportNames.fileName(baseName, now, it) }
                .firstOrNull { !displayNameExists(resolver, it) }
                ?: throw IOException("Could not choose an unused APK filename in Downloads.")

            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, APK_MIME_TYPE)
                put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS,
                )
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }

            pendingUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Android could not create an APK item in Downloads.")

            val output = resolver.openOutputStream(pendingUri, "w")
                ?: throw IOException("Android could not open the Downloads item for writing.")
            source.inputStream().use { input ->
                output.use { destination -> input.copyTo(destination, 64 * 1024) }
            }

            val published = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            if (resolver.update(pendingUri, published, null, null) != 1) {
                throw IOException("Android did not publish the APK in Downloads.")
            }

            return verify(resolver, pendingUri, displayName)
        } catch (error: Exception) {
            pendingUri?.let { uri -> runCatching { resolver.delete(uri, null, null) } }
            if (error is IOException) throw error
            throw IOException("Could not save the APK to Downloads: ${error.message ?: error.javaClass.simpleName}", error)
        }
    }

    @Suppress("DEPRECATION")
    private fun exportLegacy(context: Context, source: File, appName: String): ExportedApk {
        if (ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.WRITE_EXTERNAL_STORAGE,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            throw IOException("Android needs storage access to save this APK to Downloads. Allow storage access and try again.")
        }

        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!downloads.exists() && !downloads.mkdirs()) {
            throw IOException("Could not create the public Downloads folder.")
        }
        if (!downloads.isDirectory) throw IOException("The public Downloads location is unavailable.")

        val now = System.currentTimeMillis()
        val displayName = (0..10_000)
            .asSequence()
            .map { ApkExportNames.fileName(appName, now, it) }
            .map { File(downloads, it) }
            .firstOrNull { candidate ->
                try {
                    candidate.createNewFile()
                } catch (_: IOException) {
                    false
                }
            }?.name ?: throw IOException("Could not choose an unused APK filename in Downloads.")
        val destination = File(downloads, displayName)

        try {
            source.inputStream().use { input ->
                FileOutputStream(destination).use { output ->
                    input.copyTo(output, 64 * 1024)
                    output.fd.sync()
                }
            }

            val scannedUri = scanFile(context, destination)
            val uri = scannedUri ?: findScannedUri(context.contentResolver, destination)
                ?: runCatching {
                    FileProvider.getUriForFile(context, "${context.packageName}.files", destination)
                }.getOrNull()
                ?: throw IOException("The APK was copied, but Android could not make it available for installation or sharing.")

            return verify(context.contentResolver, uri, displayName)
        } catch (error: Exception) {
            runCatching { destination.delete() }
            if (error is IOException) throw error
            throw IOException("Could not save the APK to Downloads: ${error.message ?: error.javaClass.simpleName}", error)
        }
    }

    private fun scanFile(context: Context, file: File): Uri? {
        val result = java.util.concurrent.atomic.AtomicReference<Uri?>()
        val completed = java.util.concurrent.CountDownLatch(1)
        android.media.MediaScannerConnection.scanFile(
            context,
            arrayOf(file.absolutePath),
            arrayOf(APK_MIME_TYPE),
        ) { _, uri ->
            result.set(uri)
            completed.countDown()
        }
        if (!completed.await(15, java.util.concurrent.TimeUnit.SECONDS)) return null
        return result.get()
    }

    @Suppress("DEPRECATION")
    private fun findScannedUri(resolver: ContentResolver, file: File): Uri? {
        val collection = MediaStore.Files.getContentUri("external")
        return runCatching {
            resolver.query(
                collection,
                arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.DATA} = ?",
                arrayOf(file.absolutePath),
                null,
            )?.use { cursor ->
                if (!cursor.moveToFirst()) null
                else Uri.withAppendedPath(collection, cursor.getLong(0).toString())
            }
        }.getOrNull()
    }

    private fun displayNameExists(resolver: ContentResolver, displayName: String): Boolean =
        resolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
            arrayOf(displayName),
            null,
        )?.use { it.moveToFirst() } ?: false

    private fun verify(resolver: ContentResolver, uri: Uri, expectedName: String): ExportedApk {
        val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val result = resolver.query(uri, columns, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) null
            else {
                val nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameColumn < 0 || sizeColumn < 0) null
                else {
                    val name = cursor.getString(nameColumn)
                    val size = cursor.getLong(sizeColumn)
                    if (name == expectedName && size > 0L) ExportedApk(uri, name, size) else null
                }
            }
        }
        return result ?: throw IOException("Android could not verify the APK in Downloads; it has not been reported as saved.")
    }

    private fun isApkContainer(file: File): Boolean {
        if (file.length() <= 1_000L) return false
        return runCatching {
            ZipFile(file).use { it.getEntry("AndroidManifest.xml") != null }
        }.getOrDefault(false)
    }
}
