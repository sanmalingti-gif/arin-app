package com.arin.builder

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.media.MediaScannerConnection
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A successfully exported APK in the phone's public Downloads folder. */
data class ExportedApk(
    val displayName: String,
    val uri: Uri,
    val sizeBytes: Long,
)

/** A received APK and its verified public Downloads copy. */
data class DownloadedApk(
    val sourceApk: File,
    val exportedApk: ExportedApk,
)

/**
 * Storage operations used by the shared export pipeline. Keeping the naming, collision,
 * copy/publish/verify and cleanup sequence here makes it testable without a device.
 */
internal interface ApkExportBackend<T, U> {
    fun existingNames(): Set<String>
    fun create(displayName: String): T
    fun copy(source: File, target: T)
    fun publish(target: T)
    fun verify(target: T, expectedDisplayName: String): Long
    fun uri(target: T): U
    fun delete(target: T)
}

internal data class ApkExportReceipt<T, U>(
    val displayName: String,
    val target: T,
    val uri: U,
    val sizeBytes: Long,
)

/**
 * Shared export sequence. A target is cleaned up unless its published item is verified.
 * The backend's verification must check the exact requested display name.
 */
internal object ApkExportPipeline {
    fun <T, U> export(
        source: File,
        appName: String,
        completionTimeMillis: Long,
        backend: ApkExportBackend<T, U>,
    ): ApkExportReceipt<T, U> {
        if (!source.isFile || source.length() <= 0L) {
            throw IOException("The signed APK source is missing or empty.")
        }

        val usedNames = backend.existingNames()
        var collision = 0
        var target: T? = null
        var displayName: String

        while (true) {
            displayName = ApkExportNames.fileName(appName, completionTimeMillis, collision)
            if (displayName !in usedNames) {
                try {
                    target = backend.create(displayName)
                    break
                } catch (error: NameAlreadyExistsException) {
                    collision++
                }
            } else {
                collision++
            }
            if (collision > 100_000) {
                throw IOException("Couldn't choose a unique APK name in Downloads.")
            }
        }

        val created = target ?: throw IOException("Couldn't create the APK in Downloads.")
        try {
            backend.copy(source, created)
            backend.publish(created)
            val verifiedSize = backend.verify(created, displayName)
            if (verifiedSize <= 0L) {
                throw IOException("The APK appeared in Downloads with an empty file.")
            }
            if (verifiedSize != source.length()) {
                throw IOException("The APK saved in Downloads is incomplete.")
            }
            return ApkExportReceipt(displayName, created, backend.uri(created), verifiedSize)
        } catch (error: Exception) {
            runCatching { backend.delete(created) }
            throw error
        }
    }
}

/** Raised by a backend when another writer claimed a name after the collision check. */
internal class NameAlreadyExistsException(message: String) : IOException(message)

/** Exports a signed APK to the phone's public Downloads and verifies the published item. */
object ApkExport {
    const val APK_MIME_TYPE = "application/vnd.android.package-archive"

    private val exportLock = Any()

    /**
     * Uses the APK's own application label when Android can read it, falling back to Arin's
     * supplied name and then the source filename.
     */
    fun appName(context: Context, apk: File): String {
        val packageLabel = runCatching {
            @Suppress("DEPRECATION")
            val info = context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
            info?.applicationInfo?.let { applicationInfo ->
                applicationInfo.sourceDir = apk.absolutePath
                applicationInfo.publicSourceDir = apk.absolutePath
                context.packageManager.getApplicationLabel(applicationInfo).toString()
            }
        }.getOrNull()?.trim().orEmpty()

        if (packageLabel.isNotBlank()) return packageLabel
        val fileLabel = apk.nameWithoutExtension.trim()
        return fileLabel.ifBlank { "app" }
    }

    /**
     * Copies bytes from the actual signed APK source. On Android 10 and newer it writes through
     * MediaStore Downloads and clears IS_PENDING only after copying. Older versions use the
     * compatible public Downloads directory and media scanner.
     */
    fun export(
        context: Context,
        apk: File,
        appName: String = appName(context, apk),
        completionTimeMillis: Long = System.currentTimeMillis(),
    ): ExportedApk = synchronized(exportLock) {
        if (!apk.isFile || apk.length() <= 0L) {
            throw IOException("The signed APK source is missing or empty.")
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            exportWithMediaStore(context, apk, appName, completionTimeMillis)
        } else {
            exportWithLegacyDownloads(context, apk, appName, completionTimeMillis)
        }
    }

    private fun exportWithMediaStore(
        context: Context,
        source: File,
        appName: String,
        completionTimeMillis: Long,
    ): ExportedApk {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

        val backend = object : ApkExportBackend<Uri, Uri> {
            override fun existingNames(): Set<String> {
                val names = LinkedHashSet<String>()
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
                            names += cursor.getString(nameColumn)
                        }
                    }
                } ?: throw IOException("Couldn't check existing APK names in Downloads.")
                return names
            }

            override fun create(displayName: String): Uri {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                    put(MediaStore.MediaColumns.MIME_TYPE, APK_MIME_TYPE)
                    put(
                        MediaStore.MediaColumns.RELATIVE_PATH,
                        Environment.DIRECTORY_DOWNLOADS,
                    )
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                return resolver.insert(collection, values)
                    ?: throw IOException("Couldn't create the APK entry in Downloads.")
            }

            override fun copy(source: File, target: Uri) {
                val output = resolver.openOutputStream(target, "w")
                    ?: throw IOException("Couldn't open the Downloads item for writing.")
                source.inputStream().use { input ->
                    output.use { input.copyTo(it, 64 * 1024) }
                }
            }

            override fun publish(target: Uri) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                if (resolver.update(target, values, null, null) <= 0) {
                    throw IOException("Couldn't publish the APK in Downloads.")
                }
            }

            override fun verify(target: Uri, expectedDisplayName: String): Long {
                resolver.query(
                    target,
                    arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    if (!cursor.moveToFirst()) {
                        throw IOException("The APK could not be found after saving to Downloads.")
                    }
                    val nameColumn = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                    val sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameColumn < 0 || sizeColumn < 0) {
                        throw IOException("Downloads couldn't verify the saved APK.")
                    }
                    val actualName = cursor.getString(nameColumn)
                    val size = cursor.getLong(sizeColumn)
                    if (actualName != expectedDisplayName) {
                        throw IOException("Downloads returned a different APK name than expected.")
                    }
                    if (size <= 0L) {
                        throw IOException("Downloads returned an empty APK.")
                    }
                    return size
                } ?: throw IOException("Downloads couldn't verify the saved APK.")
            }

            override fun uri(target: Uri): Uri = target

            override fun delete(target: Uri) {
                resolver.delete(target, null, null)
            }
        }

        val receipt = ApkExportPipeline.export(source, appName, completionTimeMillis, backend)
        return ExportedApk(receipt.displayName, receipt.uri, receipt.sizeBytes)
    }

    @Suppress("DEPRECATION")
    private fun exportWithLegacyDownloads(
        context: Context,
        source: File,
        appName: String,
        completionTimeMillis: Long,
    ): ExportedApk {
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!downloads.exists() && !downloads.mkdirs()) {
            throw IOException("Couldn't create the public Downloads folder.")
        }
        if (!downloads.isDirectory) {
            throw IOException("The public Downloads path isn't a folder.")
        }

        data class LegacyTarget(
            val file: File,
            var scannedUri: Uri? = null,
        )

        val backend = object : ApkExportBackend<LegacyTarget, Uri> {
            override fun existingNames(): Set<String> =
                downloads.list()?.toSet()
                    ?: throw IOException("Couldn't check existing APK names in Downloads.")

            override fun create(displayName: String): LegacyTarget {
                val file = File(downloads, displayName)
                if (!file.createNewFile()) {
                    throw NameAlreadyExistsException("That APK name already exists.")
                }
                return LegacyTarget(file)
            }

            override fun copy(source: File, target: LegacyTarget) {
                source.inputStream().use { input ->
                    target.file.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
                }
            }

            override fun publish(target: LegacyTarget) {
                val latch = CountDownLatch(1)
                var scannedUri: Uri? = null
                MediaScannerConnection.scanFile(
                    context,
                    arrayOf(target.file.absolutePath),
                    arrayOf(APK_MIME_TYPE),
                ) { _, uri ->
                    scannedUri = uri
                    latch.countDown()
                }
                if (!latch.await(15, TimeUnit.SECONDS)) {
                    throw IOException("The APK was copied, but Android couldn't finish scanning it into Downloads.")
                }
                target.scannedUri = scannedUri
                    ?: throw IOException("Android couldn't publish the APK in Downloads.")
            }

            override fun verify(target: LegacyTarget, expectedDisplayName: String): Long {
                val uri = target.scannedUri
                    ?: throw IOException("Android couldn't find the APK in Downloads.")
                context.contentResolver.query(
                    uri,
                    arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                    null,
                    null,
                    null,
                )?.use { cursor ->
                    if (!cursor.moveToFirst()) {
                        throw IOException("The APK could not be found after saving to Downloads.")
                    }
                    val nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameColumn < 0 || sizeColumn < 0) {
                        throw IOException("Downloads couldn't verify the saved APK.")
                    }
                    val actualName = cursor.getString(nameColumn)
                    val size = cursor.getLong(sizeColumn)
                    if (actualName != expectedDisplayName) {
                        throw IOException("Downloads returned a different APK name than expected.")
                    }
                    if (size <= 0L) {
                        throw IOException("Downloads returned an empty APK.")
                    }
                    return size
                } ?: throw IOException("Downloads couldn't verify the saved APK.")
            }

            override fun uri(target: LegacyTarget): Uri =
                target.scannedUri ?: throw IOException("Android couldn't publish the APK in Downloads.")

            override fun delete(target: LegacyTarget) {
                target.scannedUri?.let { runCatching { context.contentResolver.delete(it, null, null) } }
                target.file.delete()
            }
        }

        val receipt = ApkExportPipeline.export(source, appName, completionTimeMillis, backend)
        return ExportedApk(receipt.displayName, receipt.uri, receipt.sizeBytes)
    }
}
