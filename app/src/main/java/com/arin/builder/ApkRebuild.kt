package com.arin.builder

import android.content.Context
import com.arin.terminal.Linux
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/**
 * Rebuilds a decoded APK project back into an installable APK, signs it, and exports the signed result
 * to the phone's public Downloads folder before returning it to any caller.
 */
object ApkRebuild {

    const val PROJECTS_DIR = "/root/files/rea"

    data class Project(val name: String, val linuxPath: String, val modified: Long)

    fun projects(context: Context): List<Project> {
        val dir = File(Linux.rootfs(context), "root/files/rea")
        val subs = dir.listFiles { f -> f.isDirectory }?.toList().orEmpty()
        return subs
            .map { Project(it.name, "$PROJECTS_DIR/${it.name}", it.lastModified()) }
            .sortedByDescending { it.modified }
    }

    fun newestProject(context: Context): Project? = projects(context).firstOrNull()

    @Serializable
    private data class RebuildState(val projectPath: String, val stage: String)

    private val json = Json { ignoreUnknownKeys = true }
    private fun stateFile(context: Context) = File(context.filesDir, "rebuild-state.json")

    fun markRunning(context: Context, projectPath: String) {
        runCatching { stateFile(context).writeText(json.encodeToString(RebuildState(projectPath, "running"))) }
    }

    fun clearState(context: Context) {
        runCatching { stateFile(context).delete() }
    }

    fun resumable(context: Context): String? {
        val f = stateFile(context)
        if (!f.exists()) return null
        val state = runCatching { json.decodeFromString<RebuildState>(f.readText()) }.getOrNull() ?: return null
        if (state.stage != "running") return null
        val dir = File(Linux.rootfs(context), state.projectPath.removePrefix("/"))
        return if (dir.exists()) state.projectPath else null
    }

    class RebuildError(message: String) : Exception(message)

    suspend fun rebuildAndSign(
        context: Context,
        projectLinuxPath: String,
        log: (String) -> Unit = {},
    ): File = withContext(Dispatchers.IO) {
        if (!Linux.installed(context)) throw RebuildError("The built-in Linux isn't installed yet.")
        val rebuildHelper = File(Linux.rootfs(context), "root/.arin/rebuild-sign.sh")
        if (!rebuildHelper.exists()) {
            throw RebuildError("The rebuild tools aren't installed yet. Install the Android tools in the reverse-engineering chat first.")
        }
        val outLinux = "/root/files/rebuilt-signed.apk"
        val result = Linux.run(
            context,
            "bash ${Linux.REBUILD_SIGN_SCRIPT} '${projectLinuxPath.replace("'", "'\\''")}' '$outLinux'",
            timeoutMs = 20 * 60_000L,
            onOutput = log,
        )
        if (result.exitCode != 0 || result.error != null) {
            throw RebuildError(result.error ?: result.stderr.trim().takeLast(400).ifBlank { "Rebuild failed." })
        }
        val printed = result.stdout.trim().lines().lastOrNull { it.isNotBlank() }?.trim()
            ?: throw RebuildError("Rebuild finished but produced no APK path.")
        val builtInLinux = File(Linux.rootfs(context), printed.removePrefix("/"))
        if (!builtInLinux.exists()) throw RebuildError("Couldn't find the rebuilt APK at $printed.")
        val outDir = File(context.cacheDir, "rebuilt-apks").apply {
            if (!exists() && !mkdirs()) throw RebuildError("Couldn't create the temporary folder for the rebuilt APK.")
        }
        val name = File(printed).name.ifBlank { "rebuilt-signed.apk" }
        val destination = File(outDir, "${UUID.randomUUID()}-$name")
        builtInLinux.inputStream().use { input ->
            destination.outputStream().use { output -> input.copyTo(output, 1 shl 16) }
        }

        try {
            ApkInstaller.export(context, destination, ApkExport.appName(context, destination))
        } catch (error: Exception) {
            destination.delete()
            throw RebuildError("The signed APK was created, but could not be saved to Downloads: ${error.message ?: "unknown export error"}")
        }
        destination
    }
}
