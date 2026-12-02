package com.arin.builder

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A verified APK item in the phone's public Downloads folder. */
data class ExportedApk(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
)

/** A received APK and the verified copy saved on the phone. */
data class DownloadedApk(
    val sourceApk: File,
    val exportedApk: ExportedApk,
)

object ApkExport {
    const val APK_MIME_TYPE = "application/vnd.android.package-archive"
    private const val SCAN_TIMEOUT_SECONDS = 30L
    private val exportLock = Any()

    /**
     * Copies [sourceApk] to the phone's public Downloads folder and returns only after the
     * published item has been queried and verified.
     */
    fun export(
        context: Context,
        sourceApk: File,
        appName: String = appName(context, sourceApk),
        completionTimeMillis: Long = System.currentTimeMillis(),
    ): ExportedApk = synchronized(exportLock) {
        if (!sourceApk.isFile || !sourceApk.canRead() || sourceApk.length() <= 0L) {
            throw IOException("The signed APK source is missing, unreadable, or empty.")
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            exportWithMediaStore(context, sourceApk, appName, completionTimeMillis)
        } else {
            exportForLegacyAndroid(context, sourceApk, appName, completionTimeMillis)
        }
    }

    /** Best available human-readable name from the APK; otherwise use its filename. */
    @Suppress("DEPRECATION")
    fun appName(context: Context, apk: File): String {
        val label = runCatching {
            val info = context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
            info?.applicationInfo?.let { application ->
                application.sourceDir = apk.absolutePath
                application.publicSourceDir = apk.absolutePath
                application.loadLabel(context.packageManager)?.toString()
            }
        }.getOrNull()?.trim().orEmpty()
        return label.ifBlank { apk.nameWithoutExtension.ifBlank { "app" } }
    }

    private fun exportWithMediaStore(
        context: Context,
        sourceApk: File,
        appName: String,
        completionTimeMillis: Long,
    ): ExportedApk {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val displayName = ApkExportNames.uniqueFileName(
            appName,
            completionTimeMillis,
            queryNames(resolver, collection),
        )
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, APK_MIME_TYPE)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val itemUri = resolver.insert(collection, values)
            ?: throw IOException("Android couldn't create the APK item in Downloads.")
        var published = false
        try {
            val output = resolver.openOutputStream(itemUri, "w")
                ?: throw IOException("Android couldn't open the APK item in Downloads.")
            sourceApk.inputStream().buffered().use { input ->
                output.buffered().use { destination -> input.copyTo(destination, 64 * 1024) }
            }

            val publish = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            if (resolver.update(itemUri, publish, null, null) != 1) {
                throw IOException("Android couldn't publish the APK in Downloads.")
            }
            published = true

            return verifyItem(resolver, itemUri, displayName)
        } catch (error: Exception) {
            // Remove a partial or unverified item, including one already made visible.
            runCatching { resolver.delete(itemUri, null, null) }
            throw if (error is IOException) error else IOException(
                "Couldn't export the APK to Downloads: ${error.message ?: error.javaClass.simpleName}",
                error,
            )
        } finally {
            if (!published) runCatching { resolver.delete(itemUri, null, null) }
        }
    }

    @Suppress("DEPRECATION")
    private fun exportForLegacyAndroid(
        context: Context,
        sourceApk: File,
        appName: String,
        completionTimeMillis: Long,
    ): ExportedApk {
        if (context.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            throw IOException("Storage permission is needed to save this APK to Downloads on this Android version.")
        }

        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!downloads.exists() && !downloads.mkdirs()) {
            throw IOException("Couldn't create the public Downloads folder.")
        }

        val existing = downloads.listFiles().orEmpty().map { it.name }.toSet()
        val displayName = ApkExportNames.uniqueFileName(appName, completionTimeMillis, existing)
        val destination = File(downloads, displayName)
        if (!destination.createNewFile()) {
            throw IOException("Couldn't reserve a unique APK filename in Downloads.")
        }

        try {
            sourceApk.inputStream().buffered().use { input ->
                destination.outputStream().buffered().use { output -> input.copyTo(output, 64 * 1024) }
            }
            if (destination.length() <= 0L) throw IOException("The APK copy in Downloads is empty.")

            val latch = CountDownLatch(1)
            var scannedUri: Uri? = null
            android.media.MediaScannerConnection.scanFile(
                context,
                arrayOf(destination.absolutePath),
                arrayOf(APK_MIME_TYPE),
            ) { _, uri ->
                scannedUri = uri
                latch.countDown()
            }
            if (!latch.await(SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                throw IOException("Android didn't finish adding the APK to Downloads.")
            }
            val uri = scannedUri ?: findLegacyMediaUri(context.contentResolver, destination)
                ?: throw IOException("Android couldn't verify the APK in Downloads.")
            val exported = verifyItem(context.contentResolver, uri, displayName)
            if (exported.sizeBytes <= 0L) throw IOException("The APK in Downloads is empty.")
            return exported
        } catch (error: Exception) {
            runCatching { destination.delete() }
            throw if (error is IOException) error else IOException(
                "Couldn't export the APK to Downloads: ${error.message ?: error.javaClass.simpleName}",
                error,
            )
        }
    }

    private fun queryNames(resolver: ContentResolver, collection: Uri): Set<String> {
        val names = mutableSetOf<String>()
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
        resolver: ContentResolver,
        uri: Uri,
        expectedName: String,
    ): ExportedApk {
        resolver.query(
            uri,
            arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE),
            null,
            null,
            null,
        )?.use { cursor ->
            if (!cursor.moveToFirst()) throw IOException("The APK couldn't be found after saving.")
            val nameIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
            val sizeIndex = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
            if (nameIndex < 0 || sizeIndex < 0) {
                throw IOException("Android couldn't verify the saved APK's name and size.")
            }
            val actualName = cursor.getString(nameIndex)
            val size = cursor.getLong(sizeIndex)
            if (actualName != expectedName) {
                throw IOException("The saved APK filename didn't match the requested filename.")
            }
            if (size <= 0L) throw IOException("The saved APK is empty.")
            return ExportedApk(uri, actualName, size)
        }
        throw IOException("Android couldn't verify the saved APK in Downloads.")
    }

    @Suppress("DEPRECATION")
    private fun findLegacyMediaUri(resolver: ContentResolver, file: File): Uri? {
        val collection = MediaStore.Files.getContentUri("external")
        resolver.query(
            collection,
            arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.DATA} = ?",
            arrayOf(file.absolutePath),
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                return Uri.withAppendedPath(collection, cursor.getLong(0).toString())
            }
        }
        return null
    }
}
