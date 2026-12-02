package com.arin.builder

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Pure filename rules shared by the exporter and its unit tests. */
object ApkExportNames {
    private val timestampFormat = ThreadLocal.withInitial {
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply {
            timeZone = TimeZone.getDefault()
            isLenient = false
        }
    }

    fun sanitizeAppName(appName: String): String {
        val normalized = appName.trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
            .take(80)
            .trim('_')
        return normalized.ifBlank { "app" }
    }

    fun timestamp(millis: Long): String = timestampFormat.get()!!.format(Date(millis))

    fun fileName(appName: String, millis: Long): String =
        "${sanitizeAppName(appName)}_${timestamp(millis)}.apk"

    /**
     * Uses the requested timestamp for the first choice. If that exact name exists, appends a
     * numeric suffix before the extension rather than overwriting any existing download.
     */
    fun uniqueName(appName: String, millis: Long, exists: (String) -> Boolean): String {
        val base = fileName(appName, millis)
        if (!exists(base)) return base

        val stem = base.removeSuffix(".apk")
        var suffix = 1
        while (true) {
            val candidate = "${stem}_$suffix.apk"
            if (!exists(candidate)) return candidate
            suffix++
        }
    }
}
