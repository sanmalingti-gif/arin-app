package com.arin.builder

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** A verified APK copy in the phone's public Downloads folder. */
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
 * Exports APKs on the phone, rather than on a build host. API 29 and newer use the Downloads
 * collection so this works with scoped storage. Older Android versions use the public Downloads
 * directory and scan the resulting file into the media database.
 */
object ApkExport {
    const val APK_MIME_TYPE = "application/vnd.android.package-archive"

    private val exportLock = Any()

    /** Best-effort name from the APK's application label, falling back to its filename. */
    fun appName(context: Context, apk: File): String {
        val archiveLabel = runCatching {
            @Suppress("DEPRECATION")
            val info = context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
            val applicationInfo = info?.applicationInfo ?: return@runCatching null
            applicationInfo.sourceDir = apk.absolutePath
            applicationInfo.publicSourceDir = apk.absolutePath
            context.packageManager.getApplicationLabel(applicationInfo)?.toString()
        }.getOrNull()

        return archiveLabel
            ?.takeIf { it.isNotBlank() && it != "unknown" }
            ?: apk.nameWithoutExtension
                .removeSuffix("-signed")
                .removeSuffix("_signed")
                .ifBlank { "app" }
    }

    /**
     * Copies [apk] to public Downloads and returns only after the exact display name and a
     * non-zero size have been verified.
     */
    fun export(context: Context, apk: File, appName: String = appName(context, apk)): ExportedApk {
        if (!apk.isFile || !apk.canRead() || apk.length() <= 0L) {
            throw IOException("The signed APK source is missing or empty.")
        }

        return synchronized(exportLock) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                exportWithMediaStore(context, apk, appName)
            } else {
                exportWithLegacyDownloads(context, apk, appName)
            }
        }
    }

    private fun exportWithMediaStore(context: Context, source: File, appName: String): ExportedApk {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val occupiedNames = queryDisplayNames(resolver, collection)
        val name = ApkExportNames.nextFilename(appName, System.currentTimeMillis(), occupiedNames)

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, APK_MIME_TYPE)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val itemUri = resolver.insert(collection, values)
            ?: throw IOException("Android couldn't create the APK in Downloads.")

        try {
            val output = resolver.openOutputStream(itemUri, "w")
                ?: throw IOException("Android couldn't open the Downloads item for writing.")
            source.inputStream().use { input ->
                output.use { destination -> input.copyTo(destination, COPY_BUFFER_SIZE) }
            }

            val published = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            if (resolver.update(itemUri, published, null, null) <= 0) {
                throw IOException("Android couldn't publish the APK in Downloads.")
            }

            val verified = queryItem(resolver, itemUri)
                ?: throw IOException("The APK was copied, but Android couldn't verify it in Downloads.")
            if (verified.first != name || verified.second <= 0L) {
                throw IOException("The APK was copied, but its Downloads name or size didn't pass verification.")
            }
            return ExportedApk(itemUri, name, verified.second)
        } catch (error: Exception) {
            runCatching { resolver.delete(itemUri, null, null) }
            if (error is IOException) throw error
            throw IOException("Couldn't save the APK to Downloads: ${error.message ?: error.javaClass.simpleName}", error)
        }
    }

    @Suppress("DEPRECATION")
    private fun exportWithLegacyDownloads(context: Context, source: File, appName: String): ExportedApk {
        val directory = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!directory.exists() && !directory.mkdirs()) {
            throw IOException("Couldn't create the phone's Downloads folder.")
        }
        if (!directory.isDirectory || !directory.canWrite()) {
            throw IOException("The phone's Downloads folder isn't writable.")
        }

        val name = ApkExportNames.nextFilename(
            appName,
            System.currentTimeMillis(),
            directory.listFiles().orEmpty().mapTo(mutableSetOf()) { it.name },
        )
        val destination = File(directory, name)
        if (!destination.createNewFile()) {
            throw IOException("Couldn't reserve a unique APK filename in Downloads.")
        }

        try {
            source.inputStream().use { input ->
                FileOutputStream(destination).use { output ->
                    input.copyTo(output, COPY_BUFFER_SIZE)
                    output.fd.sync()
                }
            }

            val size = destination.length()
            if (!destination.isFile || destination.name != name || size <= 0L) {
                throw IOException("The APK was copied, but its Downloads file didn't pass verification.")
            }

            val scannedUri = scanFile(context, destination)
            val uri = scannedUri ?: runCatching {
                FileProvider.getUriForFile(context, "${context.packageName}.files", destination)
            }.getOrElse {
                throw IOException("The APK was copied, but Android couldn't provide access to it.", it)
            }
            return ExportedApk(uri, name, size)
        } catch (error: Exception) {
            runCatching { destination.delete() }
            if (error is IOException) throw error
            throw IOException("Couldn't save the APK to Downloads: ${error.message ?: error.javaClass.simpleName}", error)
        }
    }

    private fun queryDisplayNames(
        resolver: android.content.ContentResolver,
        collection: Uri,
    ): MutableSet<String> {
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

    private fun queryItem(
        resolver: android.content.ContentResolver,
        uri: Uri,
    ): Pair<String, Long>? {
        resolver.query(
            uri,
            arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE),
            null,
            null,
            null,
        )?.use { cursor ->
            if (!cursor.moveToFirst()) return null
            val nameColumn = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
            val sizeColumn = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
            if (nameColumn < 0 || sizeColumn < 0) return null
            val name = cursor.getString(nameColumn) ?: return null
            val size = cursor.getLong(sizeColumn)
            return name to size
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun scanFile(context: Context, file: File): Uri? {
        val result = java.util.concurrent.atomic.AtomicReference<Uri?>()
        val finished = java.util.concurrent.CountDownLatch(1)
        android.media.MediaScannerConnection.scanFile(
            context,
            arrayOf(file.absolutePath),
            arrayOf(APK_MIME_TYPE),
        ) { _, uri ->
            result.set(uri)
            finished.countDown()
        }
        runCatching { finished.await(10, java.util.concurrent.TimeUnit.SECONDS) }
        return result.get()
    }

    private const val COPY_BUFFER_SIZE = 64 * 1024
}

/** Generates filesystem-safe, timestamped names and avoids overwriting existing Downloads items. */
object ApkExportNames {
    private val timestampFormat = ThreadLocal.withInitial {
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply {
            timeZone = TimeZone.getDefault()
            isLenient = false
        }
    }

    fun sanitizeAppName(appName: String): String {
        val safe = appName
            .trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9._-]+"), "_")
            .replace(Regex("_+"), "_")
            .trim('.', '_', '-', ' ')
        return safe.ifBlank { "app" }
    }

    fun filename(appName: String, completionTimeMillis: Long): String {
        val stamp = timestampFormat.get().format(Date(completionTimeMillis))
        return "${sanitizeAppName(appName)}_$stamp.apk"
    }

    /** Returns the timestamped name, adding a numeric suffix when that name is already taken. */
    fun nextFilename(
        appName: String,
        completionTimeMillis: Long,
        existingNames: Set<String>,
    ): String {
        val base = filename(appName, completionTimeMillis)
        if (base !in existingNames) return base

        val stem = base.removeSuffix(".apk")
        var suffix = 1
        while ("${stem}_$suffix.apk" in existingNames) suffix++
        return "${stem}_$suffix.apk"
    }
}
