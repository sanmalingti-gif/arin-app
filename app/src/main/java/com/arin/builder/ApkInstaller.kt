package com.arin.builder

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File

/** Downloads a built APK inside the app, checks it, exports it to phone Downloads, and opens Android's installer. */
object ApkInstaller {

    /** Size in bytes if [url] really serves a file, else null. */
    suspend fun check(url: String): Long? = withContext(Dispatchers.IO) {
        runCatching {
            Http.client.newCall(Request.Builder().url(url).head().build()).execute().use { r ->
                if (!r.isSuccessful) null else (r.header("Content-Length")?.toLongOrNull() ?: 0L).takeIf { it > 0 }
            }
        }.getOrNull()
    }

    /** Retains the old API while ensuring the phone export happens before a caller can install the APK. */
    suspend fun download(context: Context, url: String, onProgress: (Float) -> Unit): File =
        downloadExported(context, url, onProgress).sourceApk

    /** Downloads, validates, then exports the APK on this phone before returning either file or install action. */
    suspend fun downloadExported(context: Context, url: String, onProgress: (Float) -> Unit): DownloadedApk =
        withContext(Dispatchers.IO) {
            val dir = File(context.cacheDir, "apks").apply { mkdirs() }
            val name = url.substringAfterLast('/').substringBefore('?').ifBlank { "app.apk" }
            val out = File(dir, name)
            Http.client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IllegalStateException("Download failed (HTTP ${response.code}). The build may still be publishing — try again in a minute.")
                }
                val body = response.body ?: throw IllegalStateException("Download failed (empty).")
                val total = body.contentLength()
                body.byteStream().use { input ->
                    out.outputStream().use { output ->
                        val buffer = ByteArray(1 shl 16)
                        var done = 0L
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            done += count
                            if (total > 0) onProgress(done.toFloat() / total)
                            com.arin.selffix.InstallProgress.bytes(name, done, total)
                        }
                    }
                }
            }

            val valid = out.length() > 1000 &&
                out.inputStream().use { input ->
                    val header = ByteArray(2)
                    input.read(header) == 2 && header[0] == 'P'.code.toByte() && header[1] == 'K'.code.toByte()
                } &&
                runCatching {
                    java.util.zip.ZipFile(out).use { zip -> zip.getEntry("AndroidManifest.xml") != null }
                }.getOrDefault(false)
            if (!valid) {
                out.delete()
                throw IllegalStateException("The downloaded file isn't a valid APK. Try again, or open the link in the browser.")
            }

            // This is deliberately on the phone and before any installation attempt.
            val exported = ApkExport.export(context, out, ApkExport.appName(context, out))
            DownloadedApk(out, exported)
        }

    /** Exports a locally produced/rebuilt signed APK before exposing any install action. */
    fun export(context: Context, apk: File, appName: String = ApkExport.appName(context, apk)): ExportedApk =
        ApkExport.export(context, apk, appName)

    /** Shared ordering point: export must finish and verify before the install callback can run. */
    internal fun <T> exportBeforeInstall(export: () -> T, install: (T) -> Unit) {
        val exported = export()
        install(exported)
    }

    /** Opens Android's installer only after a valid export has been completed. */
    fun install(context: Context, apk: File) {
        exportBeforeInstall(
            export = { ApkExport.export(context, apk, ApkExport.appName(context, apk)) },
            install = { installExported(context, apk, it) },
        )
    }

    fun installExported(context: Context, sourceApk: File, exported: ExportedApk) {
        if (Build.VERSION.SDK_INT >= 26 && !context.packageManager.canRequestPackageInstalls()) {
            runCatching {
                context.startActivity(
                    Intent(
                        android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + context.packageName),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            throw IllegalStateException("Allow \"Install unknown apps\" for Arin, return to Arin, and tap Install.")
        }

        val uri = if (Build.VERSION.SDK_INT >= 29) {
            exported.uri
        } else {
            FileProvider.getUriForFile(context, context.packageName + ".files", sourceApk)
        }
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, ApkExport.APK_MIME_TYPE)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    fun share(context: Context, exported: ExportedApk, title: String) {
        val intent = Intent(Intent.ACTION_SEND)
            .setType(ApkExport.APK_MIME_TYPE)
            .putExtra(Intent.EXTRA_STREAM, exported.uri)
            .putExtra(Intent.EXTRA_SUBJECT, title)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(Intent.createChooser(intent, "Share APK").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
