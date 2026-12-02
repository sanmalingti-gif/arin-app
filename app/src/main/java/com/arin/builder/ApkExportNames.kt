package com.arin.builder

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Pure filename helpers, kept separate so naming and collision behavior can be tested without Android. */
internal object ApkExportNames {
    fun sanitizeAppName(appName: String): String {
        val withoutExtension = appName.trim().removeSuffix(".apk").removeSuffix(".APK")
        val safe = withoutExtension
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9._-]+"), "_")
            .trim('_', '.', '-', ' ')
            .take(80)
        return safe.ifBlank { "app" }
    }

    fun displayName(appName: String, completionTimeMillis: Long, existingNames: Set<String>): String {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply {
            timeZone = TimeZone.getDefault()
        }.format(Date(completionTimeMillis))
        val stem = "${sanitizeAppName(appName)}_$timestamp"
        var candidate = "$stem.apk"
        var collision = 1
        while (candidate in existingNames) {
            candidate = "${stem}_$collision.apk"
            collision++
        }
        return candidate
    }
}
