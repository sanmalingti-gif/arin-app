package com.arin.builder

import android.Manifest
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.media.MediaScannerConnection
import androidx.core.content.ContextCompat
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A phone-side, verified copy of a signed APK in the public Downloads folder. */
data class ExportedApk(
    val uri: Uri,
    val displayName: String,
    val size: Long,
    /** Present for the pre-Android-10 public-folder implementation. */
    val file: File? = null,
)

object ApkExport {
    private val exported = java.util.concurrent.ConcurrentHashMap<String, ExportedApk>()
    private val exportLock = Any()

    /**
     * Copies bytes from the actual APK source, then makes the Downloads item visible and verifies its metadata.
     * Callers must treat an exception as an export failure and must not tell the person that it was saved.
     */
    fun export(context: Context, source: File, appName: String = appName(context, source)): ExportedApk {
        require(source.isFile && source.length() > 0L) { "The signed APK source is missing or empty." }
        val key = sourceKey(source)
        exported[key]?.let { cached ->
            if (cached.size == source.length() && verified(context.contentResolver, cached.uri, cached.displayName)) return cached
            exported.remove(key)
        }

        synchronized(exportLock) {
            exported[key]?.let { cached ->
                if (cached.size == source.length() && verified(context.contentResolver, cached.uri, cached.displayName)) return cached
                exported.remove(key)
            }
            val time = System.currentTimeMillis()
            return if (Build.VERSION.SDK_INT >= 29) {
                exportMediaStore(context, source, appName, time).also { exported[key] = it }
            } else {
                exportLegacy(context, source, appName, time).also { exported[key] = it }
            }
        }
    }

    /** Finds the installed app's human-readable APK label, falling back to its source filename. */
    fun appName(context: Context, source: File): String {
        val label = runCatching {
            @Suppress("DEPRECATION")
            val info = context.packageManager.getPackageArchiveInfo(source.absolutePath, 0)
            info?.applicationInfo?.let { appInfo ->
                appInfo.sourceDir = source.absolutePath
                appInfo.publicSourceDir = source.absolutePath
                appInfo.loadLabel(context.packageManager)?.toString()
            }
        }.getOrNull()?.trim().orEmpty()
        return label.ifBlank { source.nameWithoutExtension.ifBlank { "app" } }
    }

    private fun sourceKey(source: File): String =
        "${source.canonicalPath}:${source.lastModified()}:${source.length()}"

    fun sanitizedAppName(appName: String): String {
        val normalized = appName.trim().lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_', '.', '-')
            .take(64)
            .trimEnd('_', '.', '-')
        return normalized.ifBlank { "app" }
    }

    /** Pure naming function also used by tests. The first collision is suffixed without replacing any item. */
    fun uniqueName(appName: String, timeMillis: Long, exists: (String) -> Boolean): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date(timeMillis))
        val base = "${sanitizedAppName(appName)}_$stamp"
        var candidate = "$base.apk"
        var collision = 1
        while (exists(candidate)) {
            candidate = "${base}_$collision.apk"
            collision++
        }
        return candidate
    }

    private fun exportMediaStore(context: Context, source: File, appName: String, time: Long): ExportedApk {
        val resolver = context.contentResolver
        var inserted: Uri? = null
        try {
            val name = uniqueName(appName, time) { name ->
                existsInDownloads(resolver, name)
            }
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "application/vnd.android.package-archive")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            inserted = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Android couldn't create the APK in Downloads.")
            resolver.openOutputStream(inserted, "w")?.use { output ->
                source.inputStream().use { input -> input.copyTo(output, 64 * 1024) }
            } ?: throw IllegalStateException("Android couldn't open the new Downloads item.")
            val published = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            if (resolver.update(inserted, published, null, null) <= 0) {
                throw IllegalStateException("Android couldn't publish the APK in Downloads.")
            }
            val size = querySize(resolver, inserted, name)
            if (size <= 0L) throw IllegalStateException("The APK was copied but its Downloads item could not be verified.")
            return ExportedApk(inserted, name, size)
        } catch (e: Exception) {
            inserted?.let { runCatching { resolver.delete(it, null, null) } }
            throw IllegalStateException("Couldn't export the signed APK to Downloads: ${e.message ?: "unknown storage error"}", e)
        }
    }

    private fun exportLegacy(context: Context, source: File, appName: String, time: Long): ExportedApk {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            throw IllegalStateException("Allow Arin storage access to save APKs to Downloads on this Android version.")
        }
        val directory = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!directory.exists() && !directory.mkdirs()) {
            throw IllegalStateException("Couldn't create the phone's Downloads folder.")
        }

        var destination: File? = null
        var name = ""
        var collision = 0
        while (collision < 10_000) {
            val candidateName = uniqueName(appName, time) { suffix ->
                File(directory, suffix).exists()
            }
            val candidate = File(directory, candidateName)
            if (candidate.createNewFile()) {
                destination = candidate
                name = candidateName
                break
            }
            collision++
        }
        val target = destination ?: throw IllegalStateException("Couldn't choose a unique APK filename in Downloads.")
        try {
            source.inputStream().use { input ->
                FileOutputStream(target, false).use { output -> input.copyTo(output, 64 * 1024) }
            }
            if (target.length() <= 0L) throw IllegalStateException("The APK copy in Downloads is empty.")

            val latch = CountDownLatch(1)
            var scannedUri: Uri? = null
            MediaScannerConnection.scanFile(
                context,
                arrayOf(target.absolutePath),
                arrayOf("application/vnd.android.package-archive"),
            ) { _, uri ->
                scannedUri = uri
                latch.countDown()
            }
            if (!latch.await(15, TimeUnit.SECONDS)) {
                throw IllegalStateException("The APK was copied, but Android did not finish scanning it in Downloads.")
            }
            val uri = scannedUri ?: throw IllegalStateException("Android couldn't verify the APK in Downloads.")
            val size = querySize(context.contentResolver, uri, name)
            if (size <= 0L) throw IllegalStateException("The APK was copied but its Downloads item could not be verified.")
            return ExportedApk(uri, name, size, target)
        } catch (e: Exception) {
            runCatching { target.delete() }
            throw IllegalStateException("Couldn't export the signed APK to Downloads: ${e.message ?: "unknown storage error"}", e)
        }
    }

    private fun existsInDownloads(resolver: ContentResolver, name: String): Boolean {
        val projection = arrayOf(MediaStore.Downloads._ID)
        val selection = "${MediaStore.Downloads.DISPLAY_NAME}=? AND ${MediaStore.Downloads.RELATIVE_PATH}=?"
        return resolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            arrayOf(name, Environment.DIRECTORY_DOWNLOADS),
            null,
        )?.use { it.moveToFirst() } ?: false
    }

    private fun querySize(resolver: ContentResolver, uri: Uri, expectedName: String): Long {
        val projection = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return resolver.query(uri, projection, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use -1L
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (nameIndex < 0 || sizeIndex < 0) return@use -1L
            val actualName = cursor.getString(nameIndex)
            val size = cursor.getLong(sizeIndex)
            if (actualName == expectedName) size else -1L
        } ?: -1L
    }

    private fun verified(resolver: ContentResolver, uri: Uri, expectedName: String): Boolean =
        querySize(resolver, uri, expectedName) > 0L
}
