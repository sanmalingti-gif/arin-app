package com.arin.builder

import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

/** A completed, verified copy of an APK in the phone's public Downloads collection. */
data class ExportedApk(
    val displayName: String,
    val uri: Uri,
    val size: Long,
    val sourceApk: File,
)

/** Result of downloading a remote APK and exporting it on the phone. */
data class DownloadedApk(val sourceApk: File, val exportedApk: ExportedApk)

internal data class VerifiedExportItem(val uri: String, val size: Long)

/** Small boundary around storage operations so transaction behavior can be tested without a device. */
internal interface ApkExportBackend {
    fun nameExists(displayName: String): Boolean
    fun create(displayName: String): String
    fun copy(source: File, item: String)
    fun publish(item: String)
    fun verify(item: String, expectedName: String): VerifiedExportItem?
    fun delete(item: String)
}

/** Runs export operations in order and removes an incomplete item on every failure. */
internal fun exportTransaction(
    backend: ApkExportBackend,
    source: File,
    displayName: String,
): VerifiedExportItem {
    var item: String? = null
    try {
        item = backend.create(displayName)
        backend.copy(source, item)
        backend.publish(item)
        return backend.verify(item, displayName)
            ?: throw IllegalStateException("The APK was copied, but Downloads could not verify its name and size.")
    } catch (error: Exception) {
        item?.let { runCatching { backend.delete(it) } }
        throw error
    }
}

/** Shared phone-side export for remote builds, local builds, and signed rebuilds. */
object ApkExport {
    private val exportLock = Any()
    private val timestampFormat = "yyyyMMdd_HHmmss"

    /** Uses the APK's own displayed app label whenever Android can read it. */
    fun appName(context: Context, apk: File): String {
        val label = runCatching {
            @Suppress("DEPRECATION")
            val info = context.packageManager.getPackageArchiveInfo(apk.absolutePath, PackageManager.GET_META_DATA)
            info?.applicationInfo?.let { application ->
                application.sourceDir = apk.absolutePath
                application.publicSourceDir = apk.absolutePath
                application.loadLabel(context.packageManager)?.toString()
            }
        }.getOrNull()?.trim().orEmpty()
        return label.ifBlank { apk.nameWithoutExtension }
    }

    /** Converts any app label into a filesystem-safe, stable lowercase name. */
    fun sanitizeAppName(appName: String): String {
        val safe = appName.trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9_-]+"), "_")
            .trim('_', '-', '.')
        return safe.ifBlank { "app" }
    }

    /** Completion-time name; collision suffixes are added before the extension. */
    fun displayName(appName: String, completionTimeMillis: Long, collisionIndex: Int = 0): String {
        val timestamp = SimpleDateFormat(timestampFormat, Locale.ROOT).format(Date(completionTimeMillis))
        val suffix = if (collisionIndex <= 0) "" else "_$collisionIndex"
        return "${sanitizeAppName(appName)}_${timestamp}${suffix}.apk"
    }

    fun export(context: Context, sourceApk: File, appName: String = appName(context, sourceApk)): ExportedApk {
        requireValidApk(sourceApk)
        val appContext = context.applicationContext
        synchronized(exportLock) {
            val backend: ApkExportBackend = if (Build.VERSION.SDK_INT >= 29) {
                MediaStoreBackend(appContext)
            } else {
                LegacyDownloadsBackend(appContext)
            }
            val completionTime = System.currentTimeMillis()
            var collision = 0
            var name = displayName(appName, completionTime, collision)
            while (backend.nameExists(name)) {
                collision++
                name = displayName(appName, completionTime, collision)
            }
            val verified = try {
                exportTransaction(backend, sourceApk, name)
            } catch (error: Exception) {
                throw IllegalStateException(
                    "The signed APK could not be saved and verified in Downloads: ${error.message ?: error.javaClass.simpleName}",
                    error,
                )
            }
            if (verified.size <= 0) {
                throw IllegalStateException("The APK was copied, but Downloads reported an empty file.")
            }
            return ExportedApk(name, Uri.parse(verified.uri), verified.size, sourceApk)
        }
    }

    private fun requireValidApk(file: File) {
        if (!file.isFile || file.length() <= 0L) {
            throw IllegalArgumentException("The signed APK source is missing or empty.")
        }
        val valid = runCatching {
            ZipFile(file).use { zip -> zip.getEntry("AndroidManifest.xml") != null }
        }.getOrDefault(false)
        if (!valid) throw IllegalArgumentException("The signed APK source is not a valid APK.")
    }

    private class MediaStoreBackend(private val context: Context) : ApkExportBackend {
        private val resolver = context.contentResolver
        private val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI

        override fun nameExists(displayName: String): Boolean =
            queryByName(displayName) != null

        override fun create(displayName: String): String {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, APK_MIME_TYPE)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            return resolver.insert(collection, values)?.toString()
                ?: throw IllegalStateException("Android did not create a Downloads item.")
        }

        override fun copy(source: File, item: String) {
            val uri = Uri.parse(item)
            val output = resolver.openOutputStream(uri, "w")
                ?: throw IllegalStateException("Android could not open the Downloads item for writing.")
            FileInputStream(source).use { input ->
                output.use { destination -> input.copyTo(destination, 64 * 1024); destination.flush() }
            }
        }

        override fun publish(item: String) {
            val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            if (resolver.update(Uri.parse(item), values, null, null) != 1) {
                throw IllegalStateException("Android could not publish the completed Downloads item.")
            }
        }

        override fun verify(item: String, expectedName: String): VerifiedExportItem? {
            val uri = Uri.parse(item)
            val columns = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE)
            resolver.query(uri, columns, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                val name = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME))
                val size = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE))
                if (name != expectedName || size <= 0L) return null
                return VerifiedExportItem(uri.toString(), size)
            }
            return null
        }

        override fun delete(item: String) {
            resolver.delete(Uri.parse(item), null, null)
        }

        private fun queryByName(displayName: String): Uri? {
            val columns = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME)
            resolver.query(
                collection,
                columns,
                "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
                arrayOf(displayName),
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID))
                    return Uri.withAppendedPath(collection, id.toString())
                }
            }
            return null
        }
    }

    /**
     * API 26–28 do not have MediaStore.Downloads. Write to the public Downloads directory using
     * the legacy storage permission, then scan and query the item before reporting success.
     */
    private class LegacyDownloadsBackend(private val context: Context) : ApkExportBackend {
        private val filesByUri = HashMap<String, File>()
        private val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)

        override fun nameExists(displayName: String): Boolean {
            if (File(downloads, displayName).exists()) return true
            val collection = MediaStore.Files.getContentUri("external")
            context.contentResolver.query(
                collection,
                arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
                arrayOf(displayName),
                null,
            )?.use { return it.moveToFirst() }
            return false
        }

        override fun create(displayName: String): String {
            if (ContextCompat.checkSelfPermission(context, android.Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                throw IllegalStateException("Android storage access is required to save APKs on this older Android version.")
            }
            if (!downloads.exists() && !downloads.mkdirs()) {
                throw IllegalStateException("The public Downloads folder could not be created.")
            }
            val file = File(downloads, displayName)
            if (!file.createNewFile()) throw IllegalStateException("The Downloads filename already exists.")
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file).toString()
            filesByUri[uri] = file
            return uri
        }

        override fun copy(source: File, item: String) {
            val destination = filesByUri[item]
                ?: throw IllegalStateException("The temporary Downloads file is no longer available.")
            FileInputStream(source).use { input ->
                destination.outputStream().use { output -> input.copyTo(output, 64 * 1024); output.flush() }
            }
        }

        override fun publish(item: String) {
            val file = filesByUri[item] ?: throw IllegalStateException("The Downloads file is unavailable.")
            val latch = CountDownLatch(1)
            var scanError: Throwable? = null
            android.media.MediaScannerConnection.scanFile(
                context,
                arrayOf(file.absolutePath),
                arrayOf(APK_MIME_TYPE),
            ) { _, _ ->
                latch.countDown()
            }
            if (!latch.await(15, TimeUnit.SECONDS)) {
                scanError = IllegalStateException("Android did not finish scanning the Downloads item.")
            }
            if (scanError != null) throw scanError as Throwable
        }

        override fun verify(item: String, expectedName: String): VerifiedExportItem? {
            val file = filesByUri[item] ?: return null
            val collection = MediaStore.Files.getContentUri("external")
            val columns = arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE)
            context.contentResolver.query(
                collection,
                columns,
                "${MediaStore.MediaColumns.DATA} = ?",
                arrayOf(file.absolutePath),
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val name = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME))
                    val size = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE))
                    val id = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID))
                    if (name == expectedName && size > 0L) {
                        return VerifiedExportItem(Uri.withAppendedPath(collection, id.toString()).toString(), size)
                    }
                }
            }
            return null
        }

        override fun delete(item: String) {
            filesByUri.remove(item)?.let { runCatching { it.delete() } }
        }
    }

    const val APK_MIME_TYPE = "application/vnd.android.package-archive"
}
