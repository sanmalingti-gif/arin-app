package com.arin.builder

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipFile

/** A verified APK which can be opened by Android's installer or shared with another app. */
data class ExportedApk(
    val uri: Uri,
    val displayName: String,
    val size: Long,
)

/** The received source APK and its verified public Downloads copy. */
data class DownloadedApk(
    val sourceApk: File,
    val exportedApk: ExportedApk,
)

object ApkExport {
    const val APK_MIME_TYPE = "application/vnd.android.package-archive"

    private const val COPY_BUFFER_SIZE = 64 * 1024
    private const val MIN_APK_SIZE = 1_000L
    private val exportLock = Any()

    /**
     * The export is completed and verified before this method returns. On Android 10 and newer,
     * bytes are written to a pending MediaStore Downloads item, then published and queried again.
     */
    @Throws(IOException::class)
    fun export(context: Context, sourceApk: File, appName: String = appName(context, sourceApk)): ExportedApk {
        val appContext = context.applicationContext
        validateSignedApk(sourceApk)

        return synchronized(exportLock) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                exportWithMediaStore(appContext, sourceApk, appName)
            } else {
                exportLegacy(appContext, sourceApk, appName)
            }
        }
    }

    /** Uses the packaged app label where available, rather than trusting a temporary filename. */
    fun appName(context: Context, apk: File): String {
        val packageManager = context.packageManager
        val archive = runCatching {
            @Suppress("DEPRECATION")
            packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
        }.getOrNull()
        val archivedLabel = archive?.applicationInfo?.let { applicationInfo ->
            runCatching {
                applicationInfo.sourceDir = apk.absolutePath
                applicationInfo.publicSourceDir = apk.absolutePath
                packageManager.getApplicationLabel(applicationInfo).toString()
            }.getOrNull()
        }
        if (!archivedLabel.isNullOrBlank()) return archivedLabel

        val ownLabel = runCatching {
            packageManager.getApplicationLabel(context.applicationInfo).toString()
        }.getOrNull()
        return ownLabel?.takeIf { it.isNotBlank() } ?: "app"
    }

    internal fun validateSignedApk(file: File) {
        if (!file.isFile || file.length() <= MIN_APK_SIZE) {
            throw IOException("The APK source is missing or empty.")
        }
        val validContainer = runCatching {
            ZipFile(file).use { zip ->
                zip.getEntry("AndroidManifest.xml") != null
            }
        }.getOrDefault(false)
        if (!validContainer) throw IOException("The source is not a valid Android APK.")

        val hasV1Signature = runCatching {
            ZipFile(file).use { zip ->
                val entries = zip.entries()
                var found = false
                while (entries.hasMoreElements()) {
                    val name = entries.nextElement().name.uppercase(java.util.Locale.ROOT)
                    if (name.startsWith("META-INF/") &&
                        (name.endsWith(".RSA") || name.endsWith(".DSA") || name.endsWith(".EC"))
                    ) {
                        found = true
                        break
                    }
                }
                found
            }
        }.getOrDefault(false)

        if (!hasV1Signature && !hasV2OrNewerSignature(file)) {
            throw IOException("The APK is not signed. Only a signed APK can be exported for installation.")
        }
    }

    private fun exportWithMediaStore(context: Context, sourceApk: File, appName: String): ExportedApk {
        val resolver = context.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        val relativePath = Environment.DIRECTORY_DOWNLOADS + "/"
        val displayName = ApkExportNames.uniqueDisplayName(appName, System.currentTimeMillis()) {
            existsInDownloads(resolver, collection, it, relativePath)
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
            put(MediaStore.MediaColumns.MIME_TYPE, APK_MIME_TYPE)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val itemUri = resolver.insert(collection, values)
            ?: throw IOException("Android couldn't create an APK entry in Downloads.")

        try {
            val output = resolver.openOutputStream(itemUri, "w")
                ?: throw IOException("Android couldn't open the APK entry in Downloads.")
            sourceApk.inputStream().use { input ->
                output.use { input.copyTo(it, COPY_BUFFER_SIZE) }
            }

            val published = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            if (resolver.update(itemUri, published, null, null) <= 0) {
                throw IOException("Android couldn't publish the APK in Downloads.")
            }

            val verified = queryItem(resolver, itemUri)
            if (verified == null || verified.first != displayName || verified.second <= 0L) {
                throw IOException("The APK was written but could not be verified in Downloads.")
            }
            return ExportedApk(itemUri, verified.first, verified.second)
        } catch (error: Exception) {
            runCatching { resolver.delete(itemUri, null, null) }
            if (error is IOException) throw error
            throw IOException("Couldn't save the APK to Downloads: ${error.message ?: "unknown error"}", error)
        }
    }

    @Suppress("DEPRECATION")
    private fun exportLegacy(context: Context, sourceApk: File, appName: String): ExportedApk {
        if (context.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            throw IOException("Storage permission is needed to save an APK to Downloads on this Android version.")
        }

        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!downloads.exists() && !downloads.mkdirs()) {
            throw IOException("Couldn't create the phone's Downloads folder.")
        }
        if (!downloads.isDirectory) throw IOException("The phone's Downloads path is not a folder.")

        val displayName = ApkExportNames.uniqueDisplayName(appName, System.currentTimeMillis()) {
            File(downloads, it).exists()
        }
        val destination = File(downloads, displayName)
        if (!destination.createNewFile()) throw IOException("Couldn't reserve a new APK filename in Downloads.")

        try {
            sourceApk.inputStream().use { input ->
                destination.outputStream().use { output -> input.copyTo(output, COPY_BUFFER_SIZE) }
            }
            if (destination.length() <= 0L) throw IOException("The APK copy in Downloads is empty.")

            val scanUri = scanFile(context.contentResolver, destination)
                ?: throw IOException("Android couldn't verify the APK in Downloads after scanning it.")
            val verified = queryItem(context.contentResolver, scanUri)
            if (verified == null || verified.first != displayName || verified.second <= 0L) {
                throw IOException("The APK was written but could not be verified in Downloads.")
            }
            return ExportedApk(scanUri, verified.first, verified.second)
        } catch (error: Exception) {
            runCatching { destination.delete() }
            if (error is IOException) throw error
            throw IOException("Couldn't save the APK to Downloads: ${error.message ?: "unknown error"}", error)
        }
    }

    private fun existsInDownloads(
        resolver: ContentResolver,
        collection: Uri,
        displayName: String,
        relativePath: String,
    ): Boolean {
        val cursor = runCatching {
            resolver.query(
                collection,
                arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?",
                arrayOf(displayName, relativePath),
                null,
            )
        }.getOrNull() ?: return false
        return cursor.use { it.moveToFirst() }
    }

    private fun queryItem(resolver: ContentResolver, uri: Uri): Pair<String, Long>? {
        val cursor = resolver.query(
            uri,
            arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE),
            null,
            null,
            null,
        ) ?: return null
        return cursor.use {
            if (!it.moveToFirst()) return@use null
            val nameColumn = it.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
            val sizeColumn = it.getColumnIndex(MediaStore.MediaColumns.SIZE)
            if (nameColumn < 0 || sizeColumn < 0) return@use null
            it.getString(nameColumn) to it.getLong(sizeColumn)
        }
    }

    @Suppress("DEPRECATION")
    private fun scanFile(resolver: ContentResolver, file: File): Uri? {
        val result = AtomicReference<Uri?>()
        val completed = CountDownLatch(1)
        MediaStore.Images.Media.insertImage(
            resolver,
            file.absolutePath,
            file.name,
            null,
        )
        android.media.MediaScannerConnection.scanFile(
            resolver.contextForScanner(),
            arrayOf(file.absolutePath),
            arrayOf(APK_MIME_TYPE),
        ) { _, uri ->
            result.set(uri)
            completed.countDown()
        }
        if (!completed.await(15, TimeUnit.SECONDS)) return null
        return result.get()
    }

    private fun ContentResolver.contextForScanner(): Context =
        scannerContext.get() ?: throw IOException("Couldn't start Android's media scanner.")

    private val scannerContext = ThreadLocal<Context?>()

    private fun hasV2OrNewerSignature(file: File): Boolean = runCatching {
        RandomAccessFile(file, "r").use { apk ->
            val length = apk.length()
            if (length < 22L) return@use false
            val tailLength = minOf(length, 65_557L).toInt()
            val tail = ByteArray(tailLength)
            apk.seek(length - tailLength)
            apk.readFully(tail)

            var eocd = -1
            for (index in tail.size - 22 downTo 0) {
                if (tail[index] == 0x50.toByte() &&
                    tail[index + 1] == 0x4b.toByte() &&
                    tail[index + 2] == 0x05.toByte() &&
                    tail[index + 3] == 0x06.toByte()
                ) {
                    eocd = index
                    break
                }
            }
            if (eocd < 0 || eocd + 20 > tail.size) return@use false

            val centralDirectoryOffset = littleEndianUInt(tail, eocd + 16)
            if (centralDirectoryOffset < 24L || centralDirectoryOffset > length) return@use false

            apk.seek(centralDirectoryOffset - 16L)
            val magic = ByteArray(16)
            apk.readFully(magic)
            magic.contentEquals("APK Sig Block 42".toByteArray(Charsets.US_ASCII))
        }
    }.getOrDefault(false)

    private fun littleEndianUInt(bytes: ByteArray, offset: Int): Long =
        (bytes[offset].toLong() and 0xff) or
            ((bytes[offset + 1].toLong() and 0xff) shl 8) or
            ((bytes[offset + 2].toLong() and 0xff) shl 16) or
            ((bytes[offset + 3].toLong() and 0xff) shl 24)
}
