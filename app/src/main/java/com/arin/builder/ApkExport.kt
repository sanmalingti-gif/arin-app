package com.arin.builder

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import android.Manifest
import android.content.pm.Signature
import android.media.MediaScannerConnection
import android.database.Cursor
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A public Downloads item that has been copied and verified. */
data class ExportedApk(
    val uri: Uri,
    val displayName: String,
    val size: Long,
)

/** A received APK and its independently verified public Downloads copy. */
data class DownloadedApk(
    val sourceApk: File,
    val exportedApk: ExportedApk,
)

/**
 * Phone-side APK export. Android 10 and newer use the Downloads MediaStore collection; older
 * Android versions use the public Downloads directory and media scanning.
 */
object ApkExport {
    const val APK_MIME_TYPE = "application/vnd.android.package-archive"
    private const val COPY_BUFFER_SIZE = 64 * 1024
    private val exportLock = Any()

    fun appName(context: Context, apk: File): String {
        val packageInfo = runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
        }.getOrNull()
        val label = packageInfo?.applicationInfo?.let { info ->
            runCatching {
                info.sourceDir = apk.absolutePath
                info.publicSourceDir = apk.absolutePath
                info.loadLabel(context.packageManager).toString()
            }.getOrNull()
        }
        return label?.takeIf { it.isNotBlank() } ?: apk.nameWithoutExtension
    }

    /** Rejects empty, unparsable, or unsigned APKs before copying them into public Downloads. */
    fun validateSignedApk(apk: File) {
        if (!apk.isFile || apk.length() <= 0L) {
            throw IOException("The APK is missing or empty.")
        }
        val packageInfo = try {
            val flags = if (Build.VERSION.SDK_INT >= 28) {
                PackageManager.GET_SIGNING_CERTIFICATES
            } else {
                @Suppress("DEPRECATION")
                PackageManager.GET_SIGNATURES
            }
            @Suppress("DEPRECATION")
            apk.let { android.app.ApplicationProviderCompat.archiveInfo(apk, flags) }
        } catch (error: Throwable) {
            throw IOException("Couldn't read the APK: ${error.message ?: "invalid APK"}", error)
        } ?: throw IOException("The file is not a valid Android APK.")

        val hasCertificate = if (Build.VERSION.SDK_INT >= 28) {
            val signingInfo = packageInfo.signingInfo
            signingInfo != null && (
                signingInfo.hasMultipleSigners() ||
                    signingInfo.apkContentsSigners.orEmpty().isNotEmpty()
                )
        } else {
            @Suppress("DEPRECATION")
            packageInfo.signatures.orEmpty().isNotEmpty()
        }
        if (!hasCertificate) throw IOException("The APK is not signed.")
    }

    /**
     * Copies a valid signed APK to the phone's public Downloads and confirms its exact name and
     * nonzero size before reporting success.
     */
    fun export(context: Context, apk: File, appName: String = appName(context, apk)): ExportedApk {
        validateSignedApk(apk)
        synchronized(exportLock) {
            return if (Build.VERSION.SDK_INT >= 29) {
                exportWithMediaStore(context, apk, appName)
            } else {
                exportWithLegacyDownloads(context, apk, appName)
            }
        }
    }

    private fun exportWithMediaStore(context: Context, apk: File, appName: String): ExportedApk {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val completionTime = System.currentTimeMillis()
        val name = ApkExportNames.uniqueFileName(appName, completionTime) {
            mediaStoreNameExists(resolver, collection, it)
        }
        var insertedUri: Uri? = null

        return exportTransaction(
            create = {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, APK_MIME_TYPE)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                resolver.insert(collection, values)
                    ?: throw IOException("Android couldn't create the APK entry in Downloads.")
            },
            copy = { uri ->
                insertedUri = uri
                copyApk(apk, resolver.openOutputStream(uri, "w"))
            },
            publish = { uri ->
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                if (resolver.update(uri, values, null, null) != 1) {
                    throw IOException("Android couldn't finish publishing the APK to Downloads.")
                }
            },
            verify = { uri ->
                val verified = queryItem(resolver, uri)
                if (verified.first != name || verified.second <= 0L) {
                    throw IOException("The APK appeared in Downloads but its name or file size could not be verified.")
                }
                ExportedApk(uri, verified.first, verified.second)
            },
            cleanup = { uri -> runCatching { resolver.delete(uri, null, null) } },
            created = { insertedUri = it },
        )
    }

    private fun exportWithLegacyDownloads(context: Context, apk: File, appName: String): ExportedApk {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            throw IOException("Storage permission is needed to save an APK to Downloads on this Android version.")
        }

        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!downloads.exists() && !downloads.mkdirs()) {
            throw IOException("Couldn't create the public Downloads folder.")
        }
        val completionTime = System.currentTimeMillis()
        val name = ApkExportNames.uniqueFileName(appName, completionTime) {
            File(downloads, it).exists()
        }
        val destination = File(downloads, name)
        if (!destination.createNewFile()) {
            throw IOException("Couldn't reserve a unique APK name in Downloads.")
        }

        try {
            copyApk(apk, destination.outputStream())
            val scannedUri = scanAndFindUri(context, destination, name)
            val verified = queryItem(context.contentResolver, scannedUri)
            if (verified.first != name || verified.second <= 0L) {
                throw IOException("The APK was copied, but its name or file size could not be verified in Downloads.")
            }
            return ExportedApk(scannedUri, verified.first, verified.second)
        } catch (error: Exception) {
            destination.delete()
            throw error
        }
    }

    private fun mediaStoreNameExists(resolver: ContentResolver, collection: Uri, name: String): Boolean {
        return resolver.query(
            collection,
            arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.DISPLAY_NAME}=? AND ${MediaStore.MediaColumns.RELATIVE_PATH}=?",
            arrayOf(name, "${Environment.DIRECTORY_DOWNLOADS}/"),
            null,
        )?.use { it.moveToFirst() } ?: false
    }

    private fun queryItem(resolver: ContentResolver, uri: Uri): Pair<String, Long> {
        resolver.query(
            uri,
            arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val name = cursor.getString(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME))
                val size = cursor.getLong(cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE))
                return name to size
            }
        }
        throw IOException("Android couldn't verify the saved APK in Downloads.")
    }

    private fun scanAndFindUri(context: Context, file: File, expectedName: String): Uri {
        val latch = CountDownLatch(1)
        var scannedUri: Uri? = null
        MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf(APK_MIME_TYPE)) { path, uri ->
            if (path == file.absolutePath) scannedUri = uri
            latch.countDown()
        }
        if (!latch.await(15, TimeUnit.SECONDS)) {
            throw IOException("The APK was copied, but Android's Downloads scan did not finish.")
        }
        val uri = scannedUri ?: throw IOException("Android couldn't add the APK to Downloads.")
        val verified = queryItem(context.contentResolver, uri)
        if (verified.first != expectedName) {
            throw IOException("Android's Downloads scan returned a different APK name.")
        }
        return uri
    }

    private fun copyApk(source: File, output: java.io.OutputStream?) {
        if (output == null) throw IOException("Android couldn't open the Downloads file for writing.")
        output.use { destination ->
            source.inputStream().use { input ->
                val buffer = ByteArray(COPY_BUFFER_SIZE)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    destination.write(buffer, 0, count)
                }
                destination.flush()
            }
        }
    }

    /**
     * Small transaction seam for exercising copy, publish, verification, and cleanup behavior in
     * local tests without Android storage services.
     */
    internal fun <T, R> exportTransaction(
        create: () -> T,
        copy: (T) -> Unit,
        publish: (T) -> Unit,
        verify: (T) -> R,
        cleanup: (T) -> Unit,
        created: (T) -> Unit = {},
    ): R {
        val item = create()
        created(item)
        try {
            copy(item)
            publish(item)
            return verify(item)
        } catch (error: Throwable) {
            runCatching { cleanup(item) }
            throw error
        }
    }
}

/**
 * Keeps PackageManager archive parsing behind a tiny call site, while still using Android's
 * supported APK parser.
 */
private object ApplicationProviderCompat {
    fun archiveInfo(apk: File, flags: Int): android.content.pm.PackageInfo? {
        val context = com.arin.ArinApp.instance
        @Suppress("DEPRECATION")
        return context.packageManager.getPackageArchiveInfo(apk.absolutePath, flags)
    }
}
