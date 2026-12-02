package com.arin.builder

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A verified APK copied to the phone's public Downloads folder. */
data class ExportedApk(
    val uri: Uri,
    val displayName: String,
    val sizeBytes: Long,
)

/** A downloaded APK and the verified public Downloads copy made from it. */
data class DownloadedApk(
    val sourceApk: File,
    val exportedApk: ExportedApk,
)

/**
 * Copies signed APKs to the phone's public Downloads folder.
 *
 * Android 10 and newer must use MediaStore: writing directly to shared storage is not a
 * compatible scoped-storage path. Older Android versions use the public Downloads directory
 * and scan the completed file into the media database.
 */
object ApkExport {
    const val APK_MIME_TYPE = "application/vnd.android.package-archive"

    private val exportLock = Any()

    /** Chooses a human-readable APK label, falling back to the source filename. */
    fun appName(context: Context, apk: File): String {
        val packageLabel = runCatching {
            @Suppress("DEPRECATION")
            val info = context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
            val applicationInfo = info?.applicationInfo ?: return@runCatching null
            applicationInfo.sourceDir = apk.absolutePath
            applicationInfo.publicSourceDir = apk.absolutePath
            context.packageManager.getApplicationLabel(applicationInfo).toString()
        }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }

        return packageLabel
            ?: apk.nameWithoutExtension.takeIf { it.isNotBlank() }
            ?: context.applicationInfo.loadLabel(context.packageManager).toString()
    }

    /**
     * Exports the actual source APK and returns only after the public item has been verified.
     * Any incomplete item created during the operation is deleted on failure.
     */
    fun export(context: Context, sourceApk: File, appName: String): ExportedApk {
        require(sourceApk.isFile) { "The signed APK source file does not exist." }
        require(sourceApk.length() > 0L) { "The signed APK source file is empty." }

        val app = context.applicationContext
        return synchronized(exportLock) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                exportWithMediaStore(app, sourceApk, appName)
            } else {
                exportLegacy(app, sourceApk, appName)
            }
        }
    }

    private fun exportWithMediaStore(context: Context, sourceApk: File, appName: String): ExportedApk {
        val resolver = context.contentResolver
        val displayName = nextMediaStoreName(context, appName)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, APK_MIME_TYPE)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Android could not create an APK in Downloads.")

        try {
            val output = resolver.openOutputStream(uri, "w")
                ?: throw IOException("Android could not open the new Downloads item for writing.")
            sourceApk.inputStream().use { input ->
                output.use { destination -> input.copyTo(destination, 64 * 1024) }
            }

            val published = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            if (resolver.update(uri, published, null, null) != 1) {
                throw IOException("Android could not publish the APK in Downloads.")
            }

            val verified = queryMediaStoreItem(context, uri)
            if (verified.first != displayName || verified.second <= 0L) {
                throw IOException("The APK was copied, but its Downloads item could not be verified.")
            }
            return ExportedApk(uri, displayName, verified.second)
        } catch (error: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw error
        }
    }

    private fun nextMediaStoreName(context: Context, appName: String): String {
        val existing = HashSet<String>()
        val projection = arrayOf(MediaStore.MediaColumns.DISPLAY_NAME)
        context.contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            projection,
            "${MediaStore.MediaColumns.RELATIVE_PATH}=?",
            arrayOf(Environment.DIRECTORY_DOWNLOADS + "/"),
            null,
        )?.use { cursor ->
            val nameColumn = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
            if (nameColumn >= 0) {
                while (cursor.moveToNext()) existing += cursor.getString(nameColumn)
            }
        }
        return ApkExportNames.uniqueName(appName, System.currentTimeMillis(), existing::contains)
    }

    private fun queryMediaStoreItem(context: Context, uri: Uri): Pair<String, Long> {
        val projection = arrayOf(
            MediaStore.MediaColumns.DISPLAY_NAME,
            OpenableColumns.SIZE,
        )
        context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) throw IOException("The APK is missing from Downloads after publishing.")
            val nameIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
            val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (nameIndex < 0 || sizeIndex < 0) {
                throw IOException("Android could not verify the APK's name and size in Downloads.")
            }
            return cursor.getString(nameIndex) to cursor.getLong(sizeIndex)
        }
        throw IOException("Android could not verify the APK in Downloads.")
    }

    @Suppress("DEPRECATION")
    private fun exportLegacy(context: Context, sourceApk: File, appName: String): ExportedApk {
        if (context.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            throw IOException("Storage access is needed to save the APK to Downloads on this Android version.")
        }

        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!downloads.exists() && !downloads.mkdirs()) {
            throw IOException("Android could not create the public Downloads folder.")
        }

        val existing = downloads.listFiles().orEmpty().mapTo(HashSet()) { it.name }
        val displayName = ApkExportNames.uniqueName(appName, System.currentTimeMillis(), existing::contains)
        val destination = File(downloads, displayName)
        if (!destination.createNewFile()) {
            throw IOException("Could not reserve a unique APK filename in Downloads.")
        }

        try {
            sourceApk.inputStream().use { input ->
                destination.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
            }
            val size = destination.length()
            if (destination.name != displayName || size <= 0L) {
                throw IOException("The APK was copied, but its Downloads file could not be verified.")
            }

            val scannedUri = scanFile(context, destination)
            val uri = scannedUri ?: runCatching {
                FileProvider.getUriForFile(context, "${context.packageName}.files", destination)
            }.getOrElse {
                throw IOException("The APK was copied, but Android could not make it available for install or sharing.", it)
            }

            return ExportedApk(uri, displayName, size)
        } catch (error: Exception) {
            runCatching { destination.delete() }
            throw error
        }
    }

    @Suppress("DEPRECATION")
    private fun scanFile(context: Context, file: File): Uri? {
        val latch = CountDownLatch(1)
        var result: Uri? = null
        MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), arrayOf(APK_MIME_TYPE)) { _, uri ->
            result = uri
            latch.countDown()
        }
        if (!latch.await(10, TimeUnit.SECONDS)) return null
        return result
    }
}

/** Exports and verifies the APK before asking Android to install it. */
internal fun exportThenInstall(export: () -> ExportedApk, install: (ExportedApk) -> Unit) {
    val exported = export()
    install(exported)
}

/** Opens Android's installer with a URI grant for the verified exported APK. */
fun installExportedApk(context: Context, exported: ExportedApk) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
        runCatching {
            context.startActivity(
                Intent(
                    android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}"),
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
        throw IllegalStateException("Allow \"Install unknown apps\" for Arin, return to Arin, and tap Install.")
    }

    context.startActivity(
        Intent(Intent.ACTION_VIEW)
            .setDataAndType(exported.uri, APK_MIME_TYPE)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
    )
}

/** Shares a verified exported APK without relying on ADB. */
fun shareExportedApk(context: Context, exported: ExportedApk, title: String = exported.displayName) {
    val send = Intent(Intent.ACTION_SEND)
        .setType(APK_MIME_TYPE)
        .putExtra(Intent.EXTRA_STREAM, exported.uri)
        .putExtra(Intent.EXTRA_SUBJECT, title)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    context.startActivity(Intent.createChooser(send, "Share APK").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
}
