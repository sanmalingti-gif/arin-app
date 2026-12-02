package com.arin.builder

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Creates safe, timestamped APK names without replacing an existing download. */
object ApkExportNames {
    private val unsafeCharacters = Regex("[^A-Za-z0-9._-]+")
    private val repeatedSeparators = Regex("[._-]{2,}")

    fun sanitizeAppName(appName: String): String {
        val cleaned = appName.trim()
            .replace(unsafeCharacters, "_")
            .replace(repeatedSeparators, "_")
            .trim('.', '_', '-', ' ')
            .take(80)
            .trim('.', '_', '-', ' ')
        return cleaned.ifBlank { "app" }.lowercase(Locale.ROOT)
    }

    fun timestamp(completionTimeMillis: Long): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(completionTimeMillis))

    fun fileName(
        appName: String,
        completionTimeMillis: Long,
        collisionNumber: Int = 0,
    ): String {
        val base = "${sanitizeAppName(appName)}_${timestamp(completionTimeMillis)}"
        val collisionSuffix = if (collisionNumber <= 0) "" else "_${collisionNumber + 1}"
        return "$base$collisionSuffix.apk"
    }

    /** Returns the first name not present in [existingNames], comparing case-insensitively. */
    fun uniqueFileName(
        appName: String,
        completionTimeMillis: Long,
        existingNames: Set<String>,
    ): String {
        val existing = existingNames.mapTo(HashSet()) { it.lowercase(Locale.ROOT) }
        var collisionNumber = 0
        while (true) {
            val candidate = fileName(appName, completionTimeMillis, collisionNumber)
            if (candidate.lowercase(Locale.ROOT) !in existing) return candidate
            collisionNumber++
        }
    }
}
