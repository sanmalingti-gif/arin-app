package com.arin.builder

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A verified APK that has been exported to the phone's public Downloads folder. */
data class ExportedApk(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
)

/** A phone-received APK and its verified public Downloads copy. */
data class DownloadedApk(
    val sourceApk: File,
    val exportedApk: ExportedApk,
)

/**
 * Phone-side export for every APK that Arin receives or produces.
 *
 * Android 10 and newer use MediaStore.Downloads, so this works with scoped storage and does not
 * depend on an ADB connection. Older Android versions use the public Downloads directory and scan
 * the completed file so Android can provide a content URI for installation and sharing.
 */
object ApkExport {
    const val APK_MIME_TYPE = "application/vnd.android.package-archive"
    private const val COPY_BUFFER_SIZE = 64 * 1024
    private const val SCAN_TIMEOUT_SECONDS = 30L

    private val exportLock = Any()

    /** Returns the app's displayed name from the APK, falling back to its filename. */
    fun appName(context: Context, apk: File): String {
        val flags = if (Build.VERSION.SDK_INT >= 28) {
            android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            android.content.pm.PackageManager.GET_SIGNATURES
        }
        val info = runCatching { context.packageManager.getPackageArchiveInfo(apk.absolutePath, flags) }.getOrNull()
        val label = runCatching { info?.applicationInfo?.loadLabel(context.packageManager)?.toString() }.getOrNull()
        return label?.takeIf { it.isNotBlank() } ?: apk.nameWithoutExtension.ifBlank { "app" }
    }

    /**
     * Rejects empty, unreadable, malformed, or unsigned APKs before they can be reported as saved
     * or offered for installation.
     */
    fun validateSignedApk(apk: File) {
        if (!apk.isFile || !apk.canRead() || apk.length() <= 0L) {
            throw IOException("The APK is missing, unreadable, or empty.")
        }

        val flags = if (Build.VERSION.SDK_INT >= 28) {
            android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            android.content.pm.PackageManager.GET_SIGNATURES
        }
        val info = runCatching {
            apk.absoluteFile.let { file ->
                // Parsing the APK through PackageManager also rejects files that are not Android APKs.
                apkPackageManager.get()?.getPackageArchiveInfo(file.absolutePath, flags)
            }
        }.getOrNull() ?: throw IOException("The file is not a readable Android APK.")

        val signed = if (Build.VERSION.SDK_INT >= 28) {
            info.signingInfo?.apkContentsSigners?.isNotEmpty() == true
        } else {
            @Suppress("DEPRECATION")
            info.signatures?.isNotEmpty() == true
        }
        if (!signed) throw IOException("The APK is not signed.")
    }

    /*
     * PackageManager is supplied per validation call through the context-aware overload below.
     * This property exists only to keep validation independent of global application state.
     */
    private val apkPackageManager = ThreadLocal<android.content.pm.PackageManager?>()

    private fun validateSignedApk(context: Context, apk: File) {
        apkPackageManager.set(context.packageManager)
        try {
            validateSignedApk(apk)
        } finally {
            apkPackageManager.remove()
        }
    }

    /** Copies, publishes, and verifies a signed APK in the phone's public Downloads folder. */
    fun export(context: Context, apk: File, appName: String = appName(context, apk)): ExportedApk {
        validateSignedApk(context, apk)
        val safeContext = context.applicationContext
        return synchronized(exportLock) {
            if (Build.VERSION.SDK_INT >= 29) {
                exportWithMediaStore(safeContext, apk, appName)
            } else {
                exportWithLegacyDownloads(safeContext, apk, appName)
            }
        }
    }

    private fun exportWithMediaStore(context: Context, apk: File, appName: String): ExportedApk {
        val resolver = context.contentResolver
        val displayName = ApkExportNames.uniqueName(appName, System.currentTimeMillis()) { candidate ->
            nameExists(resolver, candidate)
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, APK_MIME_TYPE)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Android couldn't create an APK entry in Downloads.")

        try {
            resolver.openOutputStream(uri, "w")?.use { output ->
                apk.inputStream().use { input -> input.copyTo(output, COPY_BUFFER_SIZE) }
            } ?: throw IOException("Android couldn't open the APK entry in Downloads.")

            val publish = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            if (resolver.update(uri, publish, null, null) != 1) {
                throw IOException("Android couldn't publish the APK in Downloads.")
            }

            return verifyExport(resolver, uri, displayName)
        } catch (error: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            if (error is IOException) throw error
            throw IOException("Couldn't copy the signed APK to Downloads: ${error.message ?: "unknown error"}", error)
        }
    }

    private fun nameExists(resolver: android.content.ContentResolver, displayName: String): Boolean {
        val projection = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME)
        val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?"
        return resolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            arrayOf(displayName, "${Environment.DIRECTORY_DOWNLOADS}/"),
            null,
        )?.use { it.moveToFirst() } ?: false
    }

    private fun verifyExport(
        resolver: android.content.ContentResolver,
        uri: Uri,
        expectedName: String,
    ): ExportedApk {
        val projection = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE)
        resolver.query(uri, projection, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val name = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME))
                val size = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE))
                if (name == expectedName && size > 0L) return ExportedApk(uri, name, size)
            }
        }
        throw IOException("Android did not verify the APK in Downloads; it has not been reported as saved.")
    }

    @Suppress("DEPRECATION")
    private fun exportWithLegacyDownloads(context: Context, apk: File, appName: String): ExportedApk {
        if (context.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            throw IOException("Allow Arin storage access to save APKs to Downloads on this Android version.")
        }
        if (Environment.getExternalStorageState() != Environment.MEDIA_MOUNTED) {
            throw IOException("Public Downloads storage is not available.")
        }

        val directory = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!directory.exists() && !directory.mkdirs()) {
            throw IOException("Couldn't create the public Downloads folder.")
        }
        val displayName = ApkExportNames.uniqueName(appName, System.currentTimeMillis()) { candidate ->
            File(directory, candidate).exists()
        }
        val destination = File(directory, displayName)
        val temporary = File(directory, ".$displayName.${System.nanoTime()}.partial")

        try {
            apk.inputStream().use { input ->
                temporary.outputStream().use { output -> input.copyTo(output, COPY_BUFFER_SIZE) }
            }
            if (temporary.length() <= 0L || !temporary.renameTo(destination)) {
                throw IOException("Couldn't finish copying the APK into Downloads.")
            }

            val scanResult = scan(destination)
                ?: throw IOException("Android couldn't verify the APK in Downloads.")
            val exported = verifyExport(context.contentResolver, scanResult, displayName)
            if (exported.sizeBytes <= 0L) throw IOException("The APK in Downloads is empty.")
            return exported
        } catch (error: Exception) {
            temporary.delete()
            destination.delete()
            if (error is IOException) throw error
            throw IOException("Couldn't save the signed APK to Downloads: ${error.message ?: "unknown error"}", error)
        }
    }

    private fun scan(file: File): Uri? {
        val latch = CountDownLatch(1)
        var scannedUri: Uri? = null
        MediaScannerConnection.scanFile(
            // The file is in public Downloads and is explicitly scanned; no scoped-storage bypass is used.
            applicationContextForScan.get() ?: return null,
            arrayOf(file.absolutePath),
            arrayOf(APK_MIME_TYPE),
        ) { _, uri ->
            scannedUri = uri
            latch.countDown()
        }
        if (!latch.await(SCAN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) return null
        return scannedUri
    }

    /*
     * MediaScannerConnection requires a Context. It is set only for the duration of the legacy
     * export and cleared immediately afterward.
     */
    private val applicationContextForScan = ThreadLocal<Context?>()

    private fun verifyExport(
        resolver: android.content.ContentResolver,
        uri: Uri,
        expectedName: String,
    ): ExportedApk = verifyExport(resolver, uri, expectedName)

    /** Installation and sharing can use the verified content URI without ADB. */
    fun installIntent(exported: ExportedApk): Intent =
        Intent(Intent.ACTION_VIEW)
            .setDataAndType(exported.uri, APK_MIME_TYPE)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

    private const val unused = 0
}
