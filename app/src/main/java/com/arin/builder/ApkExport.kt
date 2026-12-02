package com.arin.builder

import android.content.ContentUris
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Details of an APK verified in the phone's public Downloads collection. */
data class ExportedApk(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
)

/** The phone-local received APK and its separately verified public Downloads copy. */
data class DownloadedApk(
    val sourceApk: File,
    val exportedApk: ExportedApk,
)

object ApkExport {
    const val APK_MIME_TYPE = "application/vnd.android.package-archive"
    private const val DOWNLOADS_RELATIVE_PATH = Environment.DIRECTORY_DOWNLOADS + "/"
    private val exportLock = Any()

    /** Derives a user-facing name from the APK when possible, with safe fallbacks. */
    fun appName(context: Context, apk: File): String {
        val archiveLabel = runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
                ?.applicationInfo
                ?.let { info ->
                    info.sourceDir = apk.absolutePath
                    info.publicSourceDir = apk.absolutePath
                    info.loadLabel(context.packageManager)?.toString()
                }
        }.getOrNull()?.trim().orEmpty()

        val fallback = apk.name.removeSuffix(".apk").removeSuffix(".APK")
            .takeIf { it.isNotBlank() }
            ?: context.applicationInfo.loadLabel(context.packageManager).toString()

        return ApkExportNames.sanitizeAppName(archiveLabel.ifBlank { fallback })
    }

    /**
     * Copies the actual APK bytes into public Downloads. On Android 10 and newer the item is
     * inserted as pending and only published after its bytes have been written successfully.
     * The returned value is available only after a query confirms its exact name and nonzero size.
     */
    fun export(context: Context, apk: File, appName: String = appName(context, apk)): ExportedApk {
        if (!apk.isFile || !apk.canRead() || apk.length() <= 0L) {
            throw IOException("The signed APK is missing, unreadable, or empty.")
        }

        return synchronized(exportLock) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                exportWithMediaStore(context, apk, appName)
            } else {
                exportLegacy(context, apk, appName)
            }
        }
    }

    private fun exportWithMediaStore(context: Context, apk: File, appName: String): ExportedApk {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val now = System.currentTimeMillis()
        val name = ApkExportNames.uniqueFileName(appName, now) { candidate ->
            nameExists(resolver, collection, candidate)
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, APK_MIME_TYPE)
            put(MediaStore.MediaColumns.RELATIVE_PATH, DOWNLOADS_RELATIVE_PATH)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val itemUri = resolver.insert(collection, values)
            ?: throw IOException("Android could not create an APK entry in Downloads.")

        try {
            val copied = apk.inputStream().use { input ->
                val output = resolver.openOutputStream(itemUri, "w")
                    ?: throw IOException("Android could not open the Downloads item for writing.")
                output.use { input.copyTo(it, 64 * 1024) }
            }
            if (copied <= 0L) throw IOException("The APK copy to Downloads was empty.")

            val publish = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            if (resolver.update(itemUri, publish, null, null) <= 0) {
                throw IOException("Android could not publish the APK in Downloads.")
            }

            return verify(resolver, itemUri, name)
        } catch (error: Exception) {
            runCatching { resolver.delete(itemUri, null, null) }
            if (error is IOException) throw error
            throw IOException("Couldn't save the APK to Downloads: ${error.message ?: "unknown error"}", error)
        }
    }

    @Suppress("DEPRECATION")
    private fun exportLegacy(context: Context, apk: File, appName: String): ExportedApk {
        if (ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.WRITE_EXTERNAL_STORAGE,
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            throw IOException("Storage permission is needed to save the APK to Downloads on this Android version.")
        }

        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!downloads.exists() && !downloads.mkdirs()) {
            throw IOException("Couldn't create the phone's Downloads folder.")
        }
        if (!downloads.isDirectory || !downloads.canWrite()) {
            throw IOException("The phone's Downloads folder isn't writable.")
        }

        val now = System.currentTimeMillis()
        val name = ApkExportNames.uniqueFileName(appName, now) { File(downloads, it).exists() }
        val destination = File(downloads, name)
        if (!destination.createNewFile()) {
            throw IOException("Couldn't reserve a new APK name in Downloads.")
        }

        try {
            apk.inputStream().use { input ->
                FileOutputStream(destination).use { output ->
                    input.copyTo(output, 64 * 1024)
                    output.fd.sync()
                }
            }
            if (destination.length() <= 0L) {
                throw IOException("The APK copy to Downloads was empty.")
            }

            val scannedUri = scanAndWait(context, destination)
            val uri = scannedUri ?: FileProvider.getUriForFile(
                context,
                "${context.packageName}.files",
                destination,
            )
            val result = verifyLegacy(context, uri, destination, name)
            return result
        } catch (error: Exception) {
            runCatching { destination.delete() }
            if (error is IOException) throw error
            throw IOException("Couldn't save the APK to Downloads: ${error.message ?: "unknown error"}", error)
        }
    }

    private fun nameExists(resolver: android.content.ContentResolver, collection: Uri, name: String): Boolean {
        return resolver.query(
            collection,
            arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
            arrayOf(name),
            null,
        )?.use { it.moveToFirst() } ?: false
    }

    private fun verify(
        resolver: android.content.ContentResolver,
        uri: Uri,
        expectedName: String,
    ): ExportedApk {
        val columns = arrayOf(
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
        )
        val result = resolver.query(uri, columns, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) null
            else {
                val nameIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                if (nameIndex < 0 || sizeIndex < 0) null
                else {
                    val name = cursor.getString(nameIndex)
                    val size = cursor.getLong(sizeIndex)
                    if (name == expectedName && size > 0L) ExportedApk(uri, name, size) else null
                }
            }
        }

        return result ?: throw IOException("The APK was copied, but Android could not verify it in Downloads.")
    }

    @Suppress("DEPRECATION")
    private fun verifyLegacy(
        context: Context,
        uri: Uri,
        file: File,
        expectedName: String,
    ): ExportedApk {
        val scanned = context.contentResolver.query(
            MediaStore.Files.getContentUri("external"),
            arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE),
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
            arrayOf(expectedName),
            null,
        )?.use { cursor ->
            if (!cursor.moveToFirst()) null
            else {
                val nameIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                if (nameIndex < 0 || sizeIndex < 0) null
                else {
                    val name = cursor.getString(nameIndex)
                    val size = cursor.getLong(sizeIndex)
                    if (name == expectedName && size > 0L) ExportedApk(uri, name, size) else null
                }
            }
        }
        if (scanned != null) return scanned

        if (file.name != expectedName || file.length() <= 0L) {
            throw IOException("The APK was copied, but its Downloads item could not be verified.")
        }
        return ExportedApk(uri, expectedName, file.length())
    }

    private fun scanAndWait(context: Context, file: File): Uri? {
        val latch = CountDownLatch(1)
        var scannedUri: Uri? = null
        MediaScannerConnection.scanFile(
            context,
            arrayOf(file.absolutePath),
            arrayOf(APK_MIME_TYPE),
        ) { _, uri ->
            scannedUri = uri
            latch.countDown()
        }
        if (!latch.await(15, TimeUnit.SECONDS)) {
            throw IOException("Android did not finish scanning the APK in Downloads.")
        }
        return scannedUri
    }
}
