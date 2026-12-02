package com.arin.builder

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Creates filesystem-safe, timestamped APK names without replacing an existing name. */
internal object ApkExportNames {
    private val unsafeCharacters = Regex("[^a-z0-9_-]+")

    fun sanitizeAppName(appName: String): String {
        val safe = appName.trim()
            .lowercase(Locale.ROOT)
            .replace(unsafeCharacters, "_")
            .trim('_', '-', '.')
        return safe.ifBlank { "app" }
    }

    fun timestamp(completionTimeMillis: Long): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date(completionTimeMillis))

    fun fileName(appName: String, completionTimeMillis: Long, collisionIndex: Int = 0): String {
        val suffix = if (collisionIndex == 0) "" else "_$collisionIndex"
        return "${sanitizeAppName(appName)}_${timestamp(completionTimeMillis)}$suffix.apk"
    }

    /** Returns the first unused filename, checking the original name before adding a collision suffix. */
    fun availableFileName(
        appName: String,
        completionTimeMillis: Long,
        alreadyExists: (String) -> Boolean,
    ): String {
        var collisionIndex = 0
        while (true) {
            val candidate = fileName(appName, completionTimeMillis, collisionIndex)
            if (!alreadyExists(candidate)) return candidate
            if (collisionIndex == Int.MAX_VALUE) {
                throw IllegalStateException("No unused APK filename is available.")
            }
            collisionIndex++
        }
    }
}
