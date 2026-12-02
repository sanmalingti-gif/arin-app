package com.arin.builder

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Builds filesystem-safe APK names and selects a free name without replacing an existing item. */
object ApkExportNames {
    private val timestampFormat = ThreadLocal.withInitial {
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
    }

    fun sanitizeAppName(value: String): String {
        val normalized = value
            .trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
            .take(64)
            .trimEnd('_')
        return normalized.ifBlank { "app" }
    }

    fun timestamp(timeMillis: Long): String =
        timestampFormat.get().format(Date(timeMillis))

    fun fileName(appName: String, timeMillis: Long, collision: Int = 0): String {
        val base = "${sanitizeAppName(appName)}_${timestamp(timeMillis)}"
        val suffix = if (collision == 0) "" else "_$collision"
        return "$base$suffix.apk"
    }

    /**
     * Returns the first name not already present. A collision suffix is placed after the timestamp,
     * so names remain recognizable and no existing APK is overwritten.
     */
    fun uniqueFileName(appName: String, timeMillis: Long, exists: (String) -> Boolean): String {
        var collision = 0
        while (true) {
            val candidate = fileName(appName, timeMillis, collision)
            if (!exists(candidate)) return candidate
            collision++
        }
    }
}
