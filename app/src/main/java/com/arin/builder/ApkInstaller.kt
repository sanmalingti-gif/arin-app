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

/** Receives APKs on the phone, exports them, then offers Android installation and sharing. */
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

    /** Compatibility API: returns the phone copy only after its public Downloads export is verified. */
    suspend fun download(context: Context, url: String, onProgress: (Float) -> Unit): File =
        downloadExported(context, url, onProgress).sourceApk

    /**
     * Receives the remote APK on the phone, validates it, and exports it to the phone's public
     * Downloads before returning. No ADB status is checked or needed for this export.
     */
    suspend fun downloadExported(
        context: Context,
        url: String,
        onProgress: (Float) -> Unit,
    ): DownloadedApk = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "apks").apply {
            if (!exists() && !mkdirs()) throw IOException("Couldn't create Arin's temporary APK folder.")
        }
        val received = File(dir, "received-${UUID.randomUUID()}.apk")
        try {
            Http.client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("Download failed (HTTP ${response.code}). The build may still be publishing — try again in a minute.")
                }
                val body = response.body ?: throw IOException("Download failed because the response was empty.")
                val total = body.contentLength()
                body.byteStream().use { input ->
                    received.outputStream().use { output ->
                        val buffer = ByteArray(COPY_BUFFER_SIZE)
                        var copied = 0L
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            copied += count
                            if (total > 0L) onProgress(copied.toFloat() / total)
                            com.arin.selffix.InstallProgress.bytes(received.name, copied, total)
                        }
                    }
                }
            }

            ApkExport.validateSignedApk(received)
            val exported = ApkExport.export(context, received, ApkExport.appName(context, received))
            DownloadedApk(received, exported)
        } catch (error: Exception) {
            received.delete()
            throw error
        }
    }

    /** Exports any locally produced or rebuilt signed APK to phone Downloads. */
    fun export(context: Context, apk: File, appName: String = ApkExport.appName(context, apk)): ExportedApk {
        ApkExport.validateSignedApk(apk)
        return ApkExport.export(context, apk, appName)
    }

    /**
     * Ordering seam used by installation paths: export must finish successfully before installation
     * can be attempted. A failed export prevents the install callback from running.
     */
    internal fun <T> exportBeforeInstall(export: () -> T, install: (T) -> Unit) {
        val exported = export()
        install(exported)
    }

    /** Exports and verifies a locally produced signed APK before opening Android's installer. */
    fun install(context: Context, apk: File) {
        exportBeforeInstall(
            export = { export(context, apk, ApkExport.appName(context, apk)) },
            install = { installExported(context, it) },
        )
    }

    fun installExported(context: Context, downloaded: DownloadedApk) {
        installExported(context, downloaded.exportedApk)
    }

    /** Installation uses the verified Downloads URI and never depends on ADB being available. */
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

    /** Kept for existing callers; installation always uses the verified Downloads URI. */
    fun installExported(context: Context, sourceApk: File, exported: ExportedApk) {
        installExported(context, exported)
    }

    fun share(context: Context, exported: ExportedApk, title: String) {
        val send = Intent(Intent.ACTION_SEND)
            .setType(ApkExport.APK_MIME_TYPE)
            .putExtra(Intent.EXTRA_STREAM, exported.uri)
            .putExtra(Intent.EXTRA_SUBJECT, title)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(Intent.createChooser(send, "Share APK").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private const val COPY_BUFFER_SIZE = 64 * 1024
}
