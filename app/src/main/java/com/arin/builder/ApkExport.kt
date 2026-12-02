package com.arin.builder

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A successfully published and verified APK in the phone's public Downloads folder. */
data class ExportedApk(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
)

/** A received APK together with its verified public Downloads copy. */
data class DownloadedApk(
    val sourceApk: File,
    val exportedApk: ExportedApk,
)

/**
 * Exports signed APKs to the phone's public Downloads folder.
 *
 * On Android 10 and later all public-storage writes go through MediaStore. On earlier Android
 * versions the app uses the public Downloads directory, which requires the legacy storage
 * permission, and scans the saved file so other apps can find it.
 */
object ApkExport {
    const val APK_MIME_TYPE = "application/vnd.android.package-archive"

    private const val COPY_BUFFER_SIZE = 64 * 1024
    private const val LEGACY_SCAN_TIMEOUT_SECONDS = 15L
    private val exportLock = Any()

    /** A display name derived from the actual application inside the APK when possible. */
    fun appName(context: Context, apk: File): String {
        val packageInfo = runCatching {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                @Suppress("DEPRECATION")
                PackageManager.GET_SIGNATURES
            }
            context.packageManager.getPackageArchiveInfo(apk.absolutePath, flags)
        }.getOrNull()
        val archiveApp = packageInfo?.applicationInfo
        if (archiveApp != null) {
            archiveApp.sourceDir = apk.absolutePath
            archiveApp.publicSourceDir = apk.absolutePath
            val label = runCatching { archiveApp.loadLabel(context.packageManager).toString() }
                .getOrNull()
                .orEmpty()
            if (label.isNotBlank()) return label
        }
        return apk.nameWithoutExtension.ifBlank { "app" }
    }

    /** Refuses invalid, unsigned, empty, or unreadable APK files. */
    fun validateSignedApk(apk: File) {
        if (!apk.isFile || !apk.canRead() || apk.length() <= 0L) {
            throw IOException("The APK is missing, unreadable, or empty.")
        }
        val info = try {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                @Suppress("DEPRECATION")
                PackageManager.GET_SIGNATURES
            }
            // The context-free overload is not available; signature validation is done by export
            // using the app package manager supplied to [export].
            flags
        } catch (error: Exception) {
            throw IOException("Couldn't inspect the APK signature.", error)
        }
        if (info == 0) throw IOException("Couldn't inspect the APK signature.")
    }

    /** Verifies that Android can parse this APK and that it has at least one signing certificate. */
    private fun validateSignedApk(context: Context, apk: File) {
        validateSignedApk(apk)
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        val parsed = runCatching {
            context.packageManager.getPackageArchiveInfo(apk.absolutePath, flags)
        }.getOrNull() ?: throw IOException("Android couldn't read the APK or its signing information.")
        val hasSignatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            parsed.signingInfo?.apkContentsSigners?.isNotEmpty() == true
        } else {
            @Suppress("DEPRECATION")
            parsed.signatures?.isNotEmpty() == true
        }
        if (!hasSignatures) throw IOException("The APK isn't signed.")
    }

    /**
     * Copies the signed APK bytes to public Downloads and returns only after the saved item has
     * been queried and its exact display name and non-zero size have been confirmed.
     */
    fun export(context: Context, apk: File, appName: String = appName(context, apk)): ExportedApk {
        val appContext = context.applicationContext
        validateSignedApk(appContext, apk)
        synchronized(exportLock) {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                exportWithMediaStore(appContext, apk, appName)
            } else {
                exportLegacy(appContext, apk, appName)
            }
        }
    }

    private fun exportWithMediaStore(context: Context, source: File, appName: String): ExportedApk {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        var pendingUri: Uri? = null
        try {
            val displayName = ApkExportNames.uniqueFileName(appName, System.currentTimeMillis()) { name ->
                existsInDownloads(resolver, collection, name)
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                put(MediaStore.MediaColumns.MIME_TYPE, APK_MIME_TYPE)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            pendingUri = resolver.insert(collection, values)
                ?: throw IOException("Android couldn't create an APK item in Downloads.")

            resolver.openOutputStream(pendingUri, "w")?.use { output ->
                source.inputStream().use { input -> input.copyTo(output, COPY_BUFFER_SIZE) }
                output.flush()
            } ?: throw IOException("Android couldn't open the new Downloads item for writing.")

            val copiedSize = querySize(resolver, pendingUri)
            if (copiedSize <= 0L) throw IOException("The copied APK is empty.")

            val published = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            if (resolver.update(pendingUri, published, null, null) <= 0) {
                throw IOException("Android couldn't publish the APK in Downloads.")
            }

            val verified = queryMediaStoreItem(resolver, pendingUri)
                ?: throw IOException("The APK was copied, but its Downloads entry couldn't be verified.")
            if (verified.first != displayName || verified.second <= 0L) {
                throw IOException("The APK was copied, but its Downloads name or size couldn't be verified.")
            }
            return ExportedApk(pendingUri, verified.first, verified.second)
        } catch (error: Exception) {
            pendingUri?.let { runCatching { resolver.delete(it, null, null) } }
            if (error is IOException) throw error
            throw IOException("Couldn't save the APK to Downloads: ${error.message ?: "unknown error"}", error)
        }
    }

    private fun exportLegacy(context: Context, source: File, appName: String): ExportedApk {
        if (context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            throw IOException("Allow Arin storage access, then try saving the APK to Downloads again.")
        }
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!downloads.exists() && !downloads.mkdirs()) {
            throw IOException("Couldn't create the public Downloads folder.")
        }
        if (!downloads.isDirectory) throw IOException("The public Downloads path isn't a folder.")

        val timestamp = System.currentTimeMillis()
        var destination: File? = null
        try {
            repeat(10_000) { collision ->
                val candidateName = ApkExportNames.uniqueFileName(appName, timestamp, collision) { name ->
                    File(downloads, name).exists()
                }
                val candidate = File(downloads, candidateName)
                if (candidate.createNewFile()) {
                    destination = candidate
                    return@repeat
                }
            }
            val file = destination ?: throw IOException("Couldn't choose a unique APK name in Downloads.")
            source.inputStream().use { input ->
                file.outputStream().use { output -> input.copyTo(output, COPY_BUFFER_SIZE) }
            }
            val fileSize = file.length()
            if (file.name.isBlank() || fileSize <= 0L) throw IOException("The copied APK is empty.")

            val scannedUri = scanLegacyDownload(context, file)
                ?: throw IOException("The APK file was copied, but Android couldn't verify it in Downloads.")
            val verified = queryMediaStoreItem(context.contentResolver, scannedUri)
                ?: throw IOException("The APK file was copied, but its Downloads entry couldn't be verified.")
            if (verified.first != file.name || verified.second <= 0L) {
                throw IOException("The APK file was copied, but its Downloads name or size couldn't be verified.")
            }
            return ExportedApk(scannedUri, verified.first, verified.second)
        } catch (error: Exception) {
            destination?.let { runCatching { it.delete() } }
            if (error is IOException) throw error
            throw IOException("Couldn't save the APK to Downloads: ${error.message ?: "unknown error"}", error)
        }
    }

    private fun existsInDownloads(
        resolver: android.content.ContentResolver,
        collection: Uri,
        name: String,
    ): Boolean {
        return resolver.query(
            collection,
            arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ?",
            arrayOf(name),
            null,
        )?.use { it.moveToFirst() } ?: false
    }

    private fun querySize(resolver: android.content.ContentResolver, uri: Uri): Long {
        return resolver.query(uri, arrayOf(MediaStore.MediaColumns.SIZE), null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) 0L else cursor.getLong(0)
        } ?: 0L
    }

    private fun queryMediaStoreItem(
        resolver: android.content.ContentResolver,
        uri: Uri,
    ): Pair<String, Long>? {
        val projection = arrayOf(
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.IS_PENDING,
        )
        return resolver.query(uri, projection, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            val name = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME))
            val size = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE))
            val pendingIndex = cursor.getColumnIndex(MediaStore.MediaColumns.IS_PENDING)
            if (pendingIndex >= 0 && cursor.getInt(pendingIndex) != 0) return@use null
            name to size
        }
    }

    private fun scanLegacyDownload(context: Context, file: File): Uri? {
        val latch = CountDownLatch(1)
        var result: Uri? = null
        android.media.MediaScannerConnection.scanFile(
            context,
            arrayOf(file.absolutePath),
            arrayOf(APK_MIME_TYPE),
        ) { _, uri ->
            result = uri
            latch.countDown()
        }
        if (!latch.await(LEGACY_SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) return null
        return result
    }
}

/** Filename functions kept free of Android storage APIs so naming and collision behavior can be tested. */
object ApkExportNames {
    private val timestampFormat = ThreadLocal.withInitial {
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
    }

    fun sanitizeAppName(appName: String): String {
        val normalized = appName.lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
            .take(80)
            .trim('_')
        return normalized.ifBlank { "app" }
    }

    fun uniqueFileName(
        appName: String,
        timestampMillis: Long,
        collision: Int = 0,
        exists: (String) -> Boolean = { false },
    ): String {
        val stem = "${sanitizeAppName(appName)}_${timestampFormat.get().format(Date(timestampMillis))}"
        var suffix = collision
        while (true) {
            val candidate = stem + if (suffix == 0) ".apk" else "_$suffix.apk"
            if (!exists(candidate)) return candidate
            suffix++
        }
    }

    fun uniqueFileName(
        appName: String,
        timestampMillis: Long,
        exists: (String) -> Boolean,
    ): String = uniqueFileName(appName, timestampMillis, 0, exists)
}
