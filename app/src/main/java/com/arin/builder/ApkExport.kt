package com.arin.builder

import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.media.MediaScannerConnection
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipFile

/** A verified APK item in the phone's public Downloads folder. */
data class ExportedApk(
    val uri: Uri,
    val displayName: String,
    val size: Long,
)

/** A received APK and its separately verified public Downloads copy. */
data class DownloadedApk(
    val sourceApk: File,
    val exportedApk: ExportedApk,
)

object ApkExport {
    const val APK_MIME_TYPE = "application/vnd.android.package-archive"
    private const val BUFFER_SIZE = 64 * 1024
    private const val MAX_COLLISION_ATTEMPTS = 10_000

    private val exportLock = Any()

    /**
     * Returns an app label from the APK when Android can read it, otherwise its source filename.
     */
    fun appName(context: Context, apk: File): String {
        val packageInfo = archivePackageInfo(context, apk)
        val applicationInfo = packageInfo?.applicationInfo
        val label = runCatching {
            if (applicationInfo != null) {
                applicationInfo.sourceDir = apk.absolutePath
                applicationInfo.publicSourceDir = apk.absolutePath
                applicationInfo.loadLabel(context.packageManager).toString()
            } else {
                ""
            }
        }.getOrDefault("")
        return label.ifBlank { apk.nameWithoutExtension }
    }

    /**
     * Refuses empty, unreadable, or APK files for which Android cannot find a signing certificate.
     */
    fun validateSignedApk(apk: File) {
        if (!apk.isFile || apk.length() <= 0L || !apk.canRead()) {
            throw IOException("The signed APK is missing, empty, or cannot be read.")
        }
        val context = runCatching { com.arin.ArinApp.instance }.getOrNull()
            ?: throw IOException("Arin is not ready to verify the signed APK.")
        val info = archivePackageInfo(context, apk)
            ?: throw IOException("Android could not read this APK. It may be incomplete or unsigned.")
        val signed = if (Build.VERSION.SDK_INT >= 28) {
            runCatching { info.signingInfo?.apkContentsSigners?.isNotEmpty() == true }.getOrDefault(false)
        } else {
            @Suppress("DEPRECATION")
            runCatching { info.signatures?.isNotEmpty() == true }.getOrDefault(false)
        }
        if (!signed) throw IOException("Android could not find a signing certificate in this APK.")
    }

    private fun archivePackageInfo(context: Context, apk: File) = runCatching {
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT >= 28) {
            context.packageManager.getPackageArchiveInfo(
                apk.absolutePath,
                PackageManager.GET_SIGNING_CERTIFICATES,
            )
        } else {
            context.packageManager.getPackageArchiveInfo(
                apk.absolutePath,
                PackageManager.GET_SIGNATURES,
            )
        }
    }.getOrNull()

    /**
     * Copies the actual APK source to public Downloads and returns only after querying the published item and
     * confirming its exact display name and non-zero size.
     */
    fun export(context: Context, apk: File, appName: String): ExportedApk {
        validateSignedApk(apk)
        synchronized(exportLock) {
            return if (Build.VERSION.SDK_INT >= 29) {
                exportWithMediaStore(context, apk, appName)
            } else {
                exportLegacy(context, apk, appName)
            }
        }
    }

    private fun exportWithMediaStore(context: Context, apk: File, appName: String): ExportedApk {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        var lastError: Exception? = null

        for (index in 0 until MAX_COLLISION_ATTEMPTS) {
            val displayName = ApkExportNames.fileName(appName, System.currentTimeMillis(), index)
            if (findByDisplayName(resolver, collection, displayName) != null) continue

            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, APK_MIME_TYPE)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = try {
                resolver.insert(collection, values)
                    ?: throw IOException("Android couldn't create an APK entry in Downloads.")
            } catch (error: Exception) {
                lastError = error
                continue
            }

            try {
                val copied = copyApk(apk, resolver.openOutputStream(uri, "w")
                    ?: throw IOException("Android couldn't open the APK entry in Downloads."))
                if (copied <= 0L) throw IOException("The APK copy to Downloads was empty.")

                val published = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                if (resolver.update(uri, published, null, null) != 1) {
                    throw IOException("Android couldn't publish the APK in Downloads.")
                }

                val verified = queryItem(resolver, uri)
                    ?: throw IOException("The APK was copied, but Android couldn't verify it in Downloads.")
                if (verified.first != displayName || verified.second <= 0L) {
                    throw IOException("The APK was copied, but its Downloads name or size could not be verified.")
                }
                return ExportedApk(uri, displayName, verified.second)
            } catch (error: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                throw IOException("Couldn't save the signed APK to Downloads: ${error.message ?: "unknown export error"}", error)
            }
        }
        throw IOException(
            "Couldn't choose a unique APK filename in Downloads.",
            lastError,
        )
    }

    private fun exportLegacy(context: Context, apk: File, appName: String): ExportedApk {
        if (context.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            throw IOException("Storage access is not available to save the APK to Downloads on this Android version.")
        }
        if (Environment.getExternalStorageState() != Environment.MEDIA_MOUNTED) {
            throw IOException("Public Downloads storage isn't available.")
        }

        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!downloads.exists() && !downloads.mkdirs()) {
            throw IOException("Couldn't create the public Downloads folder.")
        }

        for (index in 0 until MAX_COLLISION_ATTEMPTS) {
            val displayName = ApkExportNames.fileName(appName, System.currentTimeMillis(), index)
            val destination = File(downloads, displayName)
            if (!destination.createNewFile()) continue

            try {
                val copied = apk.inputStream().buffered().use { input ->
                    destination.outputStream().buffered().use { output ->
                        copyApk(input, output)
                    }
                }
                if (copied <= 0L) throw IOException("The APK copy to Downloads was empty.")

                val scannedUri = scanLegacyFile(context, destination)
                    ?: throw IOException("The APK was copied, but Android couldn't find it after scanning Downloads.")
                val verified = queryItem(context.contentResolver, scannedUri)
                if (verified == null || verified.first != displayName || verified.second <= 0L) {
                    throw IOException("The APK was copied, but its Downloads name or size could not be verified.")
                }
                return ExportedApk(scannedUri, displayName, verified.second)
            } catch (error: Exception) {
                destination.delete()
                throw IOException("Couldn't save the signed APK to Downloads: ${error.message ?: "unknown export error"}", error)
            }
        }
        throw IOException("Couldn't choose a unique APK filename in Downloads.")
    }

    private fun scanLegacyFile(context: Context, file: File): Uri? {
        val latch = CountDownLatch(1)
        val result = AtomicReference<Uri?>()
        MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf(APK_MIME_TYPE)) { _, uri ->
            result.set(uri)
            latch.countDown()
        }
        if (!latch.await(15, TimeUnit.SECONDS)) {
            throw IOException("Android's media scanner didn't finish checking the APK.")
        }
        return result.get()
    }

    private fun findByDisplayName(
        resolver: android.content.ContentResolver,
        collection: Uri,
        displayName: String,
    ): Uri? {
        resolver.query(
            collection,
            arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
            arrayOf(displayName),
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val id = cursor.getLong(0)
                return Uri.withAppendedPath(collection, id.toString())
            }
        }
        return null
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
            val name = cursor.getString(0) ?: return null
            val size = cursor.getLong(1)
            return name to size
        }
        return null
    }

    private fun copyApk(apk: File, output: java.io.OutputStream): Long {
        apk.inputStream().buffered().use { input ->
            output.buffered().use { bufferedOutput ->
                return copyApk(input, bufferedOutput)
            }
        }
    }

    private fun copyApk(input: java.io.InputStream, output: java.io.OutputStream): Long {
        var copied = 0L
        val buffer = ByteArray(BUFFER_SIZE)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            output.write(buffer, 0, count)
            copied += count
        }
        output.flush()
        return copied
    }

    /** Exposed internally so tests can verify copying and failure propagation without public storage. */
    internal fun copyForTest(input: java.io.InputStream, output: java.io.OutputStream): Long =
        copyApk(input, output)
}
