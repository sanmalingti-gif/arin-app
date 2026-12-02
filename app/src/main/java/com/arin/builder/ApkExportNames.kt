package com.arin.builder

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** APK Downloads filenames and collision handling, kept separate so naming can be tested without Android. */
object ApkExportNames {
    fun sanitizeAppName(appName: String): String {
        val safe = appName
            .trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9_-]+"), "_")
            .replace(Regex("_+"), "_")
            .trim('_', '-')
        return safe.ifBlank { "app" }
    }

    fun timestamp(completionTimeMillis: Long): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(completionTimeMillis))

    /**
     * Returns the requested timestamped name, or a numbered variant if the name already exists.
     * The existence check is supplied by the caller so this logic is deterministic in tests.
     */
    fun uniqueName(
        appName: String,
        completionTimeMillis: Long,
        exists: (String) -> Boolean,
    ): String {
        val stem = "${sanitizeAppName(appName)}_${timestamp(completionTimeMillis)}"
        var candidate = "$stem.apk"
        var collision = 1
        while (exists(candidate)) {
            candidate = "${stem}_$collision.apk"
            collision++
        }
        return candidate
    }
}
