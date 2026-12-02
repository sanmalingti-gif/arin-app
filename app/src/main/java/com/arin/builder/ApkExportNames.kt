package com.arin.builder

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Creates filesystem-safe names for APK copies saved to Downloads. */
internal object ApkExportNames {
    private val timestampFormat = ThreadLocal.withInitial {
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
    }

    fun sanitizeAppName(value: String): String {
        val withoutExtension = value.trim().substringBeforeLast('.', value.trim())
        val safe = withoutExtension
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9._-]+"), "_")
            .trim('.', '_', '-', ' ')
            .take(64)
        return safe.ifBlank { "app" }
    }

    fun baseName(appName: String, completedAtMillis: Long): String {
        val timestamp = timestampFormat.get().format(Date(completedAtMillis))
        return "${sanitizeAppName(appName)}_$timestamp.apk"
    }

    /**
     * Picks the first unused filename without replacing an existing item.
     * Collisions retain the timestamp and add a numeric suffix before ".apk".
     */
    fun uniqueName(appName: String, completedAtMillis: Long, alreadyExists: (String) -> Boolean): String {
        val base = baseName(appName, completedAtMillis)
        if (!alreadyExists(base)) return base

        val stem = base.removeSuffix(".apk")
        var suffix = 1
        while (true) {
            val candidate = "${stem}_$suffix.apk"
            if (!alreadyExists(candidate)) return candidate
            suffix++
        }
    }
}
