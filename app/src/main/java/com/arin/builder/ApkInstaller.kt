package com.arin.builder

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.zip.ZipFile

/** Downloads a built APK inside the app, exports it to phone Downloads, and then opens Android's installer. */
object ApkInstaller {

    /** Size in bytes if [url] serves a non-empty file, or null when it isn't available yet. */
    suspend fun check(url: String): Long? = withContext(Dispatchers.IO) {
        runCatching {
            Http.client.newCall(Request.Builder().url(url).head().build()).execute().use { response ->
                if (!response.isSuccessful) null
                else (response.header("Content-Length")?.toLongOrNull() ?: 0L).takeIf { it > 0L }
            }
        }.getOrNull()
    }

    /** Compatibility API: the phone-side export is completed before the file is returned. */
    suspend fun download(context: Context, url: String, onProgress: (Float) -> Unit): File =
        downloadExported(context, url, onProgress).sourceApk

    /**
     * Downloads onto the phone, validates the APK container, exports its exact bytes to public
     * Downloads, and returns only after that item has been published and verified.
     */
    suspend fun downloadExported(
        context: Context,
        url: String,
        onProgress: (Float) -> Unit,
    ): DownloadedApk = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "apks").apply {
            if (!exists() && !mkdirs()) throw IOException("Couldn't create Arin's temporary APK folder.")
        }
        val out = File(dir, "received-${UUID.randomUUID()}.apk")
        try {
            Http.client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("Download failed (HTTP ${response.code}). The build may still be publishing — try again in a minute.")
                }
                val body = response.body ?: throw IOException("Download failed because the response was empty.")
                val total = body.contentLength()
                body.byteStream().use { input ->
                    out.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var done = 0L
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            done += count
                            if (total > 0L) onProgress(done.toFloat() / total)
                            com.arin.selffix.InstallProgress.bytes(out.name, done, total)
                        }
                    }
                }
            }

            if (!isApkContainer(out)) {
                throw IOException("The downloaded file isn't a valid APK. Try again, or open the link in the browser.")
            }

            // This code runs on the phone after receipt, not on the remote build host.
            val exported = ApkExport.export(context, out, ApkExport.appName(context, out))
            DownloadedApk(out, exported)
        } catch (error: Exception) {
            out.delete()
            throw error
        }
    }

    /** Exports any locally produced or rebuilt signed APK to phone Downloads. */
    fun export(context: Context, apk: File, appName: String = ApkExport.appName(context, apk)): ExportedApk =
        ApkExport.export(context, apk, appName)

    /**
     * Ordering seam shared by installation paths. Export and verification must return successfully
     * before the install callback is invoked.
     */
    internal fun <T> exportBeforeInstall(export: () -> T, install: (T) -> Unit) {
        val exported = export()
        install(exported)
    }

    /** Exports and verifies first, then opens Android's package installer. */
    fun install(context: Context, apk: File) {
        exportBeforeInstall(
            export = { ApkExport.export(context, apk, ApkExport.appName(context, apk)) },
            install = { installExported(context, it) },
        )
    }

    fun installExported(context: Context, downloaded: DownloadedApk) {
        installExported(context, downloaded.exportedApk)
    }

    /** Installs from the verified Downloads URI; this does not use or depend on ADB. */
    fun installExported(context: Context, exported: ExportedApk) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            runCatching {
                context.startActivity(
                    Intent(
                        android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:${context.packageName}"),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            throw IOException("Allow \"Install unknown apps\" for Arin, return to Arin, and tap Install.")
        }

        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(exported.uri, ApkExport.APK_MIME_TYPE)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    /** Compatibility overload; installation still uses the verified Downloads copy. */
    fun installExported(context: Context, sourceApk: File, exported: ExportedApk) {
        installExported(context, exported)
    }

    fun share(context: Context, exported: ExportedApk, title: String) {
        val send = Intent(Intent.ACTION_SEND)
            .setType(ApkExport.APK_MIME_TYPE)
            .putExtra(Intent.EXTRA_STREAM, exported.uri)
            .putExtra(Intent.EXTRA_SUBJECT, title)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(
            Intent.createChooser(send, "Share APK").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    private fun isApkContainer(file: File): Boolean {
        if (!file.isFile || file.length() <= MIN_APK_SIZE) return false
        val hasZipHeader = file.inputStream().use { input ->
            val header = ByteArray(2)
            input.read(header) == 2 &&
                header[0] == 'P'.code.toByte() &&
                header[1] == 'K'.code.toByte()
        }
        if (!hasZipHeader) return false
        return runCatching {
            ZipFile(file).use { it.getEntry("AndroidManifest.xml") != null }
        }.getOrDefault(false)
    }

    private const val MIN_APK_SIZE = 1_000L
}
