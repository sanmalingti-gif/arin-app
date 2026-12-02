package com.arin.builder

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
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

/** A verified copy in the phone's public Downloads collection. */
data class ExportedApk(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
)

/** A downloaded source APK together with its verified public Downloads copy. */
data class DownloadedApk(
    val sourceApk: File,
    val exportedApk: ExportedApk,
)

/**
 * Exports a signed APK from its phone-side source into the phone's public Downloads.
 *
 * Android 10 and newer use MediaStore's Downloads collection and pending-publication flow.
 * Older Android versions use the compatible public Downloads path and media scanner.
 */
object ApkExport {
    const val APK_MIME_TYPE = "application/vnd.android.package-archive"

    private val exportLock = Any()

    fun appName(context: Context, apk: File): String {
        val archive = runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
        }.getOrNull()
        val info = archive?.applicationInfo
        if (info != null) {
            info.sourceDir = apk.absolutePath
            info.publicSourceDir = apk.absolutePath
            val label = runCatching { context.packageManager.getApplicationLabel(info).toString() }
                .getOrNull()
                .orEmpty()
            if (label.isNotBlank()) return label
        }
        return apk.nameWithoutExtension.ifBlank { "app" }
    }

    /**
     * Copies the bytes from [sourceApk], chooses a collision-free name at export completion time,
     * publishes the item, and returns only after the name and non-zero size have been verified.
     */
    fun export(context: Context, sourceApk: File, appName: String): ExportedApk = synchronized(exportLock) {
        if (!sourceApk.isFile || sourceApk.length() <= 0L) {
            throw IOException("The signed APK source is missing or empty.")
        }

        val app = context.applicationContext
        val completedAt = System.currentTimeMillis()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            exportWithMediaStore(app, sourceApk, appName, completedAt)
        } else {
            exportWithLegacyDownloads(app, sourceApk, appName, completedAt)
        }
    }

    private fun exportWithMediaStore(
        context: Context,
        sourceApk: File,
        appName: String,
        completedAt: Long,
    ): ExportedApk {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val displayName = ApkExportNames.uniqueName(appName, completedAt) { name ->
            existsByName(resolver, collection, name)
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, APK_MIME_TYPE)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val item = resolver.insert(collection, values)
            ?: throw IOException("Android couldn't create the APK in Downloads.")
        try {
            resolver.openOutputStream(item, "w")?.use { output ->
                sourceApk.inputStream().use { input -> input.copyTo(output, COPY_BUFFER_SIZE) }
            } ?: throw IOException("Android couldn't open the Downloads item for writing.")

            val published = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            if (resolver.update(item, published, null, null) != 1) {
                throw IOException("Android couldn't publish the APK in Downloads.")
            }

            return verify(resolver, item, displayName)
        } catch (error: Exception) {
            runCatching { resolver.delete(item, null, null) }
            throw IOException("Couldn't save the signed APK to Downloads: ${error.message ?: "export failed"}", error)
        }
    }

    @Suppress("DEPRECATION")
    private fun exportWithLegacyDownloads(
        context: Context,
        sourceApk: File,
        appName: String,
        completedAt: Long,
    ): ExportedApk {
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!downloads.exists() && !downloads.mkdirs()) {
            throw IOException("Couldn't create the phone's Downloads folder.")
        }

        val displayName = ApkExportNames.uniqueName(appName, completedAt) { name ->
            File(downloads, name).exists()
        }
        val destination = File(downloads, displayName)
        try {
            sourceApk.inputStream().use { input ->
                destination.outputStream().use { output -> input.copyTo(output, COPY_BUFFER_SIZE) }
            }
            if (!destination.isFile || destination.length() <= 0L) {
                throw IOException("The copied APK is empty.")
            }

            val scannedUri = scanAndGetUri(context, destination)
                ?: throw IOException("Android couldn't verify the APK in Downloads.")
            return verify(context.contentResolver, scannedUri, displayName)
        } catch (error: Exception) {
            runCatching { destination.delete() }
            throw IOException("Couldn't save the signed APK to Downloads: ${error.message ?: "export failed"}", error)
        }
    }

    private fun scanAndGetUri(context: Context, file: File): Uri? {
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
        if (!latch.await(SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            throw IOException("Android's Downloads media scan did not finish.")
        }
        return scannedUri
    }

    private fun existsByName(contextResolver: android.content.ContentResolver, collection: Uri, name: String): Boolean {
        return contextResolver.query(
            collection,
            arrayOf(MediaStore.MediaColumns._ID),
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
        val result = resolver.query(
            uri,
            arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE),
            null,
            null,
            null,
        )?.use { cursor -> readVerifiedItem(cursor, expectedName) }
            ?: throw IOException("Couldn't verify the saved APK in Downloads.")
        return ExportedApk(uri, expectedName, result)
    }

    private fun readVerifiedItem(cursor: Cursor, expectedName: String): Long {
        if (!cursor.moveToFirst()) throw IOException("Couldn't find the saved APK in Downloads.")
        val nameColumn = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
        val sizeColumn = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
        if (nameColumn < 0 || sizeColumn < 0) throw IOException("Android didn't return APK details for verification.")
        val actualName = cursor.getString(nameColumn)
        val size = cursor.getLong(sizeColumn)
        if (actualName != expectedName) throw IOException("The saved APK filename didn't match the requested filename.")
        if (size <= 0L) throw IOException("The saved APK is empty.")
        return size
    }

    private const val COPY_BUFFER_SIZE = 64 * 1024
    private const val SCAN_TIMEOUT_SECONDS = 30L
}
