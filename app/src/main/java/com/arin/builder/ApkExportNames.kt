package com.arin.builder

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Safe names for APKs exported to public Downloads. */
object ApkExportNames {
    private val timestampFormat = ThreadLocal.withInitial {
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
    }

    fun sanitizeAppName(appName: String): String {
        val normalized = appName.trim().lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9._-]+"), "_")
            .replace(Regex("_+"), "_")
            .trim('.', '_', '-', ' ')
        return normalized.ifBlank { "app" }
    }

    fun fileName(appName: String, completionTimeMillis: Long, collisionIndex: Int = 0): String {
        val base = "${sanitizeAppName(appName)}_${timestampFormat.get().format(Date(completionTimeMillis))}"
        val suffix = if (collisionIndex <= 0) "" else "_$collisionIndex"
        return "$base$suffix.apk"
    }

    /** Returns the first unoccupied name, leaving every existing APK untouched. */
    fun uniqueName(
        appName: String,
        completionTimeMillis: Long,
        exists: (String) -> Boolean,
    ): String {
        var collisionIndex = 0
        while (true) {
            val candidate = fileName(appName, completionTimeMillis, collisionIndex)
            if (!exists(candidate)) return candidate
            collisionIndex++
        }
    }
}
