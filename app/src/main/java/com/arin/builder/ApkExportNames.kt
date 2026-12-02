package com.arin.builder

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Creates safe, timestamped names for APKs exported to public Downloads. */
object ApkExportNames {
    private val timestampFormat = ThreadLocal.withInitial {
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply { isLenient = false }
    }

    fun sanitizeAppName(appName: String): String {
        val normalized = java.text.Normalizer.normalize(appName, java.text.Normalizer.Form.NFKD)
        val safe = normalized
            .lowercase(Locale.US)
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
            .take(64)
            .trimEnd('_')
        return safe.ifBlank { "app" }
    }

    fun fileName(appName: String, completionTimeMillis: Long, collisionIndex: Int = 0): String {
        val timestamp = timestampFormat.get().format(Date(completionTimeMillis))
        val suffix = if (collisionIndex <= 0) "" else "_$collisionIndex"
        return "${sanitizeAppName(appName)}_${timestamp}${suffix}.apk"
    }
}
