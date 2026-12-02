package com.arin.builder

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Generates filesystem-safe APK names using the time the export is made. */
object ApkExportNames {
    private val timestampFormat = ThreadLocal.withInitial {
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
    }

    fun sanitizeAppName(appName: String): String {
        val safe = appName
            .trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9._-]+"), "_")
            .replace(Regex("_+"), "_")
            .trim('.', '_', '-', ' ')
        return safe.ifBlank { "app" }
    }

    fun fileName(appName: String, completionTimeMillis: Long, collisionIndex: Int = 0): String {
        val stamp = timestampFormat.get().format(Date(completionTimeMillis))
        val suffix = if (collisionIndex <= 0) "" else "_$collisionIndex"
        return "${sanitizeAppName(appName)}_${stamp}${suffix}.apk"
    }
}
