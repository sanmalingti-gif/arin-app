package com.arin.builder

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/** A verified APK entry in the phone's public Downloads folder. */
data class ExportedApk(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
)

/** A received APK and the verified public Downloads copy created before any installation attempt. */
data class DownloadedApk(
    val sourceApk: File,
    val exportedApk: ExportedApk,
)

/**
 * Exports signed APKs on the phone, never on the build host.
 *
 * Android 10+ uses the Downloads MediaStore collection and publishes a pending row only after
 * copying is complete. Older Android versions use the public Downloads directory and a media scan.
 */
object ApkExport {
    const val APK_MIME_TYPE = "application/vnd.android.package-archive"

    private val exportLock = Any()

    /** The app label embedded in the APK, falling back to its file name when unavailable. */
    fun appName(context: Context, apk: File): String {
        val packageInfo = runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
        }.getOrNull()
        val archiveInfo = packageInfo?.applicationInfo
        if (archiveInfo != null) {
            archiveInfo.sourceDir = apk.absolutePath
            archiveInfo.publicSourceDir = apk.absolutePath
            val label = runCatching { context.packageManager.getApplicationLabel(archiveInfo).toString() }
                .getOrNull()
                ?.trim()
                .orEmpty()
            if (label.isNotBlank()) return label
        }
        return apk.name.removeSuffix(".apk").removeSuffix(".APK").ifBlank { "app" }
    }

    /**
     * Copies the actual signed APK bytes to Downloads and returns only after the published item
     * has been queried and verified.
     */
    fun export(context: Context, source: File, appName: String = appName(context, source)): ExportedApk {
        validateSignedApk(context, source)
        return synchronized(exportLock) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                exportMediaStore(context, source, appName)
            } else {
                exportLegacy(context, source, appName)
            }
        }
    }

    private fun validateSignedApk(context: Context, source: File) {
        if (!source.isFile || source.length() <= MIN_APK_SIZE) {
            throw IOException("The APK source is missing or empty.")
        }

        val hasManifest = runCatching {
            ZipFile(source).use { it.getEntry("AndroidManifest.xml") != null }
        }.getOrDefault(false)
        if (!hasManifest) throw IOException("The source file is not a valid APK.")

        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        @Suppress("DEPRECATION")
        val info = runCatching {
            context.packageManager.getPackageArchiveInfo(source.absolutePath, flags)
        }.getOrNull() ?: throw IOException("Android couldn't read the APK package information.")

        val signed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.let { signing ->
                signing.apkContentsSigners.isNotEmpty() || signing.signingCertificateHistory.isNotEmpty()
            } ?: false
        } else {
            @Suppress("DEPRECATION")
            !info.signatures.isNullOrEmpty()
        }
        if (!signed) throw IOException("The APK isn't signed or Android couldn't verify its signing certificate.")
    }

    private fun exportMediaStore(context: Context, source: File, appName: String): ExportedApk {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        var inserted: Uri? = null
        try {
            val displayName = nextAvailableName(context, appName)
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, APK_MIME_TYPE)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            inserted = resolver.insert(collection, values)
                ?: throw IOException("Android couldn't create an APK entry in Downloads.")

            resolver.openOutputStream(inserted, "w")?.use { output ->
                source.inputStream().use { input -> input.copyTo(output, COPY_BUFFER_SIZE) }
            } ?: throw IOException("Android couldn't open the new Downloads entry for writing.")

            val published = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            if (resolver.update(inserted, published, null, null) <= 0) {
                throw IOException("Android couldn't publish the APK in Downloads.")
            }

            return verifyMediaStoreItem(context, inserted, displayName)
        } catch (error: Exception) {
            inserted?.let { runCatching { resolver.delete(it, null, null) } }
            if (error is IOException) throw error
            throw IOException("Couldn't save the APK to Downloads: ${error.message ?: error.javaClass.simpleName}", error)
        }
    }

    private fun verifyMediaStoreItem(context: Context, uri: Uri, expectedName: String): ExportedApk {
        val columns = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE)
        context.contentResolver.query(uri, columns, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val name = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME))
                val size = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE))
                if (name == expectedName && size > 0L) return ExportedApk(uri, name, size)
            }
        }
        throw IOException("The APK was copied, but Android couldn't verify its name and file size in Downloads.")
    }

    private fun exportLegacy(context: Context, source: File, appName: String): ExportedApk {
        if (Environment.getExternalStorageState() != Environment.MEDIA_MOUNTED) {
            throw IOException("Public storage isn't available, so the APK couldn't be saved to Downloads.")
        }
        if (context.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            throw IOException("Storage permission is needed to save APKs to Downloads on this Android version.")
        }

        val directory = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!directory.exists() && !directory.mkdirs()) {
            throw IOException("Couldn't create the public Downloads folder.")
        }

        val destination = createLegacyDestination(directory, appName)
        try {
            source.inputStream().use { input ->
                destination.outputStream().use { output -> input.copyTo(output, COPY_BUFFER_SIZE) }
            }
            if (!destination.isFile || destination.length() <= 0L) {
                throw IOException("The copied APK in Downloads is empty.")
            }

            val scannedUri = scanFile(context, destination)
                ?: throw IOException("The APK was copied, but Android couldn't add it to Downloads.")
            if (destination.name != scannedUri.lastPathSegment?.substringAfterLast('/') &&
                destination.name != scannedUri.toString().substringAfterLast('/')
            ) {
                // Media scanner URIs commonly end in an item ID; the filesystem name remains authoritative.
                val verifiedFileName = destination.name
                if (verifiedFileName.isBlank()) throw IOException("Android couldn't verify the APK's Downloads name.")
            }
            return ExportedApk(scannedUri, destination.name, destination.length())
        } catch (error: Exception) {
            destination.delete()
            if (error is IOException) throw error
            throw IOException("Couldn't save the APK to Downloads: ${error.message ?: error.javaClass.simpleName}", error)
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

    private fun createLegacyDestination(directory: File, appName: String): File {
        val timestamp = System.currentTimeMillis()
        var collision = 0
        while (true) {
            val name = ApkExportNames.fileName(appName, timestamp, collision)
            val candidate = File(directory, name)
            if (candidate.createNewFile()) return candidate
            collision++
        }
    }

    private fun nextAvailableName(context: Context, appName: String): String {
        val timestamp = System.currentTimeMillis()
        var collision = 0
        while (true) {
            val candidate = ApkExportNames.fileName(appName, timestamp, collision)
            val exists = context.contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
                arrayOf(candidate),
                null,
            )?.use { it.moveToFirst() } ?: false
            if (!exists) return candidate
            collision++
        }
    }

    private const val MIN_APK_SIZE = 1_000L
    private const val COPY_BUFFER_SIZE = 64 * 1024
    private const val SCAN_TIMEOUT_SECONDS = 30L
}
