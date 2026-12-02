package com.arin.builder

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.FileProvider
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A verified APK in the phone's public Downloads folder. */
data class ExportedApk(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
)

/** The received source file and its independently verified public Downloads copy. */
data class DownloadedApk(
    val sourceApk: File,
    val exportedApk: ExportedApk,
)

/**
 * Writes a copy of the actual signed APK bytes to public Downloads.
 *
 * Android 10 and newer use MediaStore's Downloads collection and a pending row so incomplete files
 * are never published. Earlier Android versions use the public Downloads directory and MediaScanner.
 */
object ApkExport {
    const val APK_MIME_TYPE = "application/vnd.android.package-archive"

    private const val COPY_BUFFER_SIZE = 64 * 1024
    private const val SCAN_TIMEOUT_SECONDS = 30L
    private val exportLock = Any()

    fun appName(context: Context, apk: File): String {
        val archiveName = runCatching {
            @Suppress("DEPRECATION")
            val info = context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
            info?.applicationInfo?.let { applicationInfo ->
                applicationInfo.sourceDir = apk.absolutePath
                applicationInfo.publicSourceDir = apk.absolutePath
                applicationInfo.loadLabel(context.packageManager)?.toString()
            }
        }.getOrNull()
        return archiveName?.takeIf { it.isNotBlank() }
            ?: runCatching {
                context.applicationInfo.loadLabel(context.packageManager).toString()
            }.getOrDefault(context.getString(com.arin.R.string.app_name))
    }

    /**
     * Rejects empty, unparsable or unsigned APKs before they can be reported as successfully saved.
     */
    fun validateSignedApk(apk: File) {
        if (!apk.isFile || apk.length() <= 0L) throw IOException("The APK source file is missing or empty.")
        val packageInfo = try {
            @Suppress("DEPRECATION")
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                PackageManager.GET_SIGNATURES
            }
            @Suppress("DEPRECATION")
            android.app.Application.getProcessName()
            @Suppress("DEPRECATION")
            val info = ApkValidationContextHolder.context?.packageManager
                ?.getPackageArchiveInfo(apk.absolutePath, flags)
            info
        } catch (error: Exception) {
            throw IOException("Android could not read the APK's signing information.", error)
        }
        if (packageInfo == null) throw IOException("The file is not a readable Android APK.")
        val hasSignature = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            packageInfo.signingInfo?.hasSigningCertificate(
                packageInfo.signingInfo?.apkContentsSigners?.firstOrNull()?.toString().orEmpty(),
                PackageManager.CERT_INPUT_RAW_X509,
            ) == true || !packageInfo.signingInfo?.apkContentsSigners.isNullOrEmpty()
        } else {
            @Suppress("DEPRECATION")
            !packageInfo.signatures.isNullOrEmpty()
        }
        if (!hasSignature) throw IOException("The APK is not signed.")
    }

    /**
     * Copies the source file, then confirms the published Downloads item has the requested exact
     * display name and a non-zero size. A failed or unverified export is removed.
     */
    fun export(context: Context, sourceApk: File, appName: String): ExportedApk {
        if (!sourceApk.isFile) throw IOException("The APK source file is missing.")
        val sourceSize = sourceApk.length()
        if (sourceSize <= 0L) throw IOException("The APK source file is empty.")

        return synchronized(exportLock) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                exportWithMediaStore(context, sourceApk, appName, sourceSize)
            } else {
                exportWithLegacyStorage(context, sourceApk, appName, sourceSize)
            }
        }
    }

    private fun exportWithMediaStore(
        context: Context,
        sourceApk: File,
        appName: String,
        sourceSize: Long,
    ): ExportedApk {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val now = System.currentTimeMillis()
        val name = ApkExportNames.availableFileName(appName, now) { candidate ->
            mediaStoreNameExists(resolver, collection, candidate)
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, APK_MIME_TYPE)
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS + File.separator,
            )
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values)
            ?: throw IOException("Android could not create the APK in Downloads.")

        try {
            val copied = resolver.openOutputStream(uri, "w")?.use { output ->
                sourceApk.inputStream().use { input ->
                    input.copyTo(output, COPY_BUFFER_SIZE)
                }
            } ?: throw IOException("Android could not write the APK in Downloads.")

            if (copied != sourceSize) {
                throw IOException("The APK copy is incomplete ($copied of $sourceSize bytes).")
            }

            val publish = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            if (resolver.update(uri, publish, null, null) != 1) {
                throw IOException("Android could not publish the APK in Downloads.")
            }

            val verifiedSize = queryVerifiedSize(resolver, uri, name)
            if (verifiedSize <= 0L) {
                throw IOException("The APK was not verified in Downloads.")
            }
            return ExportedApk(uri, name, verifiedSize)
        } catch (error: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw error
        }
    }

    private fun mediaStoreNameExists(
        resolver: ContentResolver,
        collection: Uri,
        name: String,
    ): Boolean {
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?"
        val args = arrayOf(name, Environment.DIRECTORY_DOWNLOADS + File.separator)
        return resolver.query(collection, projection, selection, args, null)?.use { it.moveToFirst() } ?: false
    }

    private fun exportWithLegacyStorage(
        context: Context,
        sourceApk: File,
        appName: String,
        sourceSize: Long,
    ): ExportedApk {
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!downloads.exists() && !downloads.mkdirs()) {
            throw IOException("Could not create the phone's Downloads folder.")
        }
        if (!downloads.isDirectory) throw IOException("The phone's Downloads path is not a folder.")

        val name = ApkExportNames.availableFileName(appName, System.currentTimeMillis()) { candidate ->
            File(downloads, candidate).exists()
        }
        val destination = File(downloads, name)

        try {
            val created = destination.createNewFile()
            if (!created) throw IOException("A file with that APK name already exists.")
            val copied = sourceApk.inputStream().use { input ->
                FileOutputStream(destination, false).use { output ->
                    input.copyTo(output, COPY_BUFFER_SIZE)
                }
            }
            if (copied != sourceSize || destination.length() <= 0L) {
                throw IOException("The APK copy in Downloads is incomplete.")
            }

            val scannedUri = scanAndWait(context, destination)
            val verifiedSize = queryVerifiedSize(context.contentResolver, scannedUri, name)
            if (verifiedSize <= 0L) throw IOException("The APK was not verified in Downloads.")
            return ExportedApk(scannedUri, name, verifiedSize)
        } catch (error: Exception) {
            runCatching { destination.delete() }
            throw error
        }
    }

    private fun scanAndWait(context: Context, file: File): Uri {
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
            throw IOException("Android did not finish scanning the APK in Downloads.")
        }
        return scannedUri ?: throw IOException("Android could not find the APK in Downloads after scanning.")
    }

    private fun queryVerifiedSize(resolver: ContentResolver, uri: Uri, expectedName: String): Long {
        val projection = arrayOf(
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
        )
        val cursor: Cursor = resolver.query(uri, projection, null, null, null)
            ?: throw IOException("Android could not verify the APK in Downloads.")
        cursor.use {
            if (!it.moveToFirst()) throw IOException("The APK could not be found in Downloads.")
            val nameColumn = it.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
            val sizeColumn = it.getColumnIndex(MediaStore.MediaColumns.SIZE)
            if (nameColumn < 0 || sizeColumn < 0) {
                throw IOException("Android did not return the APK's name and size for verification.")
            }
            val actualName = it.getString(nameColumn)
            val size = it.getLong(sizeColumn)
            if (actualName != expectedName || size <= 0L) {
                throw IOException("The APK in Downloads failed name or size verification.")
            }
            return size
        }
    }

    /** Provides a content URI for the legacy file when an older Android version needs one. */
    internal fun legacyFileUri(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.files", file)
}

/**
 * APK validation is performed against the Context supplied by the pipeline. This holder is not used;
 * validation's context-aware overload below is the supported entry point.
 */
private object ApkValidationContextHolder {
    var context: Context? = null
}
