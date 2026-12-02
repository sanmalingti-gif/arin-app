package com.arin.builder

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.media.MediaScannerConnection
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A verified APK in the phone's public Downloads collection. */
data class ExportedApk(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
)

/** The downloaded source and the separately verified public Downloads copy. */
data class DownloadedApk(
    val sourceApk: File,
    val exportedApk: ExportedApk,
)

private interface ApkExportBackend {
    fun exists(displayName: String): Boolean
    fun begin(displayName: String): Uri
    fun copy(source: File, destination: Uri)
    fun publish(uri: Uri)
    fun verify(uri: Uri, expectedName: String): Long
    fun delete(uri: Uri)
}

/**
 * Exports signed APKs on the phone, rather than on a build host. On Android 10 and newer the APK
 * is inserted as a pending MediaStore.Downloads item, copied, published, and queried before success
 * is reported. Older Android versions use the public Downloads directory and ask the media scanner
 * to publish the completed file.
 */
object ApkExport {
    const val APK_MIME_TYPE = "application/vnd.android.package-archive"

    private val exportLock = Any()

    /** Uses the installed app name when APK metadata has it; otherwise uses the APK's filename. */
    fun appName(context: Context, apk: File): String {
        val archiveName = runCatching {
            @Suppress("DEPRECATION")
            val info = context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
            val appInfo = info?.applicationInfo ?: return@runCatching null
            appInfo.sourceDir = apk.absolutePath
            appInfo.publicSourceDir = apk.absolutePath
            appInfo.loadLabel(context.packageManager).toString()
        }.getOrNull()
        return archiveName?.takeIf { it.isNotBlank() }
            ?: apk.nameWithoutExtension.takeIf { it.isNotBlank() }
            ?: context.applicationInfo.loadLabel(context.packageManager).toString()
    }

    /** Produces a filesystem-safe, timestamped APK display name. */
    fun fileName(appName: String, completionTimeMillis: Long = System.currentTimeMillis()): String {
        val safe = appName
            .substringBeforeLast('.', appName)
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
            .ifBlank { "app" }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date(completionTimeMillis))
        return "${safe}_$stamp.apk"
    }

    /**
     * Copies and verifies [sourceApk] in the phone's public Downloads folder.
     * A numeric suffix is added when that completion-time filename already exists.
     */
    fun export(context: Context, sourceApk: File, appName: String = appName(context, sourceApk)): ExportedApk {
        require(sourceApk.isFile && sourceApk.length() > 0L) { "The signed APK is missing or empty." }
        val base = fileName(appName)
        val backend = if (Build.VERSION.SDK_INT >= 29) {
            MediaStoreDownloadsBackend(context.applicationContext)
        } else {
            LegacyDownloadsBackend(context.applicationContext)
        }

        synchronized(exportLock) {
            var suffix = 0
            while (suffix < 10_000) {
                val candidate = if (suffix == 0) base else base.removeSuffix(".apk") + "_$suffix.apk"
                if (backend.exists(candidate)) {
                    suffix++
                    continue
                }

                var destination: Uri? = null
                try {
                    destination = backend.begin(candidate)
                    backend.copy(sourceApk, destination)
                    backend.publish(destination)
                    val size = backend.verify(destination, candidate)
                    if (size <= 0L) throw IllegalStateException("The exported APK is empty.")
                    return ExportedApk(destination, candidate, size)
                } catch (error: Exception) {
                    destination?.let { runCatching { backend.delete(it) } }
                    throw IllegalStateException(
                        "Couldn't save the APK to Downloads: ${error.message ?: error.javaClass.simpleName}",
                        error,
                    )
                }
            }
        }
        throw IllegalStateException("Couldn't find an unused APK filename in Downloads.")
    }

    /** The ordered stages are shared with tests so failures cannot silently bypass cleanup. */
    internal fun exportWithBackend(
        source: File,
        appName: String,
        completionTimeMillis: Long,
        backend: ApkExportBackend,
    ): ExportedApk {
        require(source.isFile && source.length() > 0L) { "The signed APK is missing or empty." }
        val base = fileName(appName, completionTimeMillis)
        synchronized(exportLock) {
            var suffix = 0
            while (suffix < 10_000) {
                val candidate = if (suffix == 0) base else base.removeSuffix(".apk") + "_$suffix.apk"
                if (backend.exists(candidate)) {
                    suffix++
                    continue
                }

                var destination: Uri? = null
                try {
                    destination = backend.begin(candidate)
                    backend.copy(source, destination)
                    backend.publish(destination)
                    val size = backend.verify(destination, candidate)
                    if (size <= 0L) throw IllegalStateException("The exported APK is empty.")
                    return ExportedApk(destination, candidate, size)
                } catch (error: Exception) {
                    destination?.let { runCatching { backend.delete(it) } }
                    throw IllegalStateException(
                        "Couldn't save the APK to Downloads: ${error.message ?: error.javaClass.simpleName}",
                        error,
                    )
                }
            }
        }
        throw IllegalStateException("Couldn't find an unused APK filename in Downloads.")
    }

    private class MediaStoreDownloadsBackend(context: Context) : ApkExportBackend {
        private val resolver = context.contentResolver
        private val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI

        override fun exists(displayName: String): Boolean =
            queryDisplayName(collection, displayName)

        override fun begin(displayName: String): Uri {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, APK_MIME_TYPE)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            return resolver.insert(collection, values)
                ?: throw IllegalStateException("Android couldn't create a Downloads entry.")
        }

        override fun copy(source: File, destination: Uri) {
            val output = resolver.openOutputStream(destination, "w")
                ?: throw IllegalStateException("Android couldn't open the Downloads entry.")
            source.inputStream().buffered().use { input ->
                output.buffered().use { target -> input.copyTo(target, 64 * 1024) }
            }
        }

        override fun publish(uri: Uri) {
            val values = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            if (resolver.update(uri, values, null, null) != 1) {
                throw IllegalStateException("Android couldn't publish the completed APK.")
            }
        }

        override fun verify(uri: Uri, expectedName: String): Long {
            resolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.IS_PENDING),
                null,
                null,
                null,
            )?.use { cursor ->
                if (!cursor.moveToFirst()) throw IllegalStateException("The saved APK couldn't be found.")
                val name = cursor.getString(0)
                val size = cursor.getLong(1)
                val pending = cursor.getInt(2)
                if (name != expectedName) throw IllegalStateException("The saved APK filename didn't match.")
                if (pending != 0) throw IllegalStateException("The saved APK wasn't published.")
                if (size <= 0L) throw IllegalStateException("The saved APK is empty.")
                return size
            }
            throw IllegalStateException("Android couldn't verify the saved APK.")
        }

        override fun delete(uri: Uri) {
            resolver.delete(uri, null, null)
        }

        private fun queryDisplayName(collection: Uri, displayName: String): Boolean =
            resolver.query(
                collection,
                arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
                arrayOf(displayName),
                null,
            )?.use { it.moveToFirst() } ?: false
    }

    @Suppress("DEPRECATION")
    private class LegacyDownloadsBackend(context: Context) : ApkExportBackend {
        private val appContext = context.applicationContext
        private val downloads = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "",
        )
        private val createdFiles = mutableMapOf<Uri, File>()
        private val scannedUris = mutableMapOf<Uri, Uri>()

        override fun exists(displayName: String): Boolean {
            if (File(downloads, displayName).exists()) return true
            val collection = MediaStore.Files.getContentUri("external")
            return appContext.contentResolver.query(
                collection,
                arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
                arrayOf(displayName),
                null,
            )?.use { it.moveToFirst() } ?: false
        }

        override fun begin(displayName: String): Uri {
            if (!downloads.exists() && !downloads.mkdirs()) {
                throw IllegalStateException("Android couldn't open the public Downloads folder.")
            }
            val file = File(downloads, displayName)
            val stream = try {
                FileOutputStream(file, false).apply {
                    // CREATE_NEW semantics are emulated with the exclusive file creation below.
                    close()
                }
                throw IllegalStateException("A file with that name already exists.")
            } catch (_: java.io.FileNotFoundException) {
                // The exclusive creation below is the actual reservation.
                null
            } catch (_: java.nio.file.FileAlreadyExistsException) {
                throw IllegalStateException("A file with that name already exists.")
            }
            stream?.close()
            if (!file.createNewFile()) throw IllegalStateException("A file with that name already exists.")
            val uri = Uri.fromFile(file)
            createdFiles[uri] = file
            return uri
        }

        override fun copy(source: File, destination: Uri) {
            val file = createdFiles[destination] ?: throw IllegalStateException("The Downloads file reservation was lost.")
            source.inputStream().buffered().use { input ->
                FileOutputStream(file, false).buffered().use { output -> input.copyTo(output, 64 * 1024) }
            }
        }

        override fun publish(uri: Uri) {
            val file = createdFiles[uri] ?: throw IllegalStateException("The Downloads file reservation was lost.")
            val latch = CountDownLatch(1)
            var scanned: Uri? = null
            MediaScannerConnection.scanFile(
                appContext,
                arrayOf(file.absolutePath),
                arrayOf(APK_MIME_TYPE),
            ) { _, result ->
                scanned = result
                latch.countDown()
            }
            if (!latch.await(15, TimeUnit.SECONDS)) {
                throw IllegalStateException("Android's media scanner didn't finish publishing the APK.")
            }
            scannedUris[uri] = scanned ?: throw IllegalStateException("Android couldn't publish the APK to Downloads.")
        }

        override fun verify(uri: Uri, expectedName: String): Long {
            val mediaUri = scannedUris[uri] ?: throw IllegalStateException("The APK wasn't published by Android.")
            appContext.contentResolver.query(
                mediaUri,
                arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (!cursor.moveToFirst()) throw IllegalStateException("The saved APK couldn't be found.")
                val name = cursor.getString(0)
                val size = cursor.getLong(1)
                if (name != expectedName) throw IllegalStateException("The saved APK filename didn't match.")
                if (size <= 0L) throw IllegalStateException("The saved APK is empty.")
                return size
            }
            throw IllegalStateException("Android couldn't verify the saved APK.")
        }

        override fun delete(uri: Uri) {
            val file = createdFiles.remove(uri)
            if (file != null && file.exists()) file.delete()
            scannedUris.remove(uri)?.let { runCatching { appContext.contentResolver.delete(it, null, null) } }
        }
    }
}
