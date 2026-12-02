package com.arin.builder

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Builds filesystem-safe, time-stamped names for APKs exported to Downloads. */
internal object ApkExportNames {
    private val unsafeCharacters = Regex("[^a-z0-9_-]+")
    private val repeatedSeparators = Regex("[_-]{2,}")

    fun sanitizeAppName(appName: String): String {
        val safe = appName
            .trim()
            .lowercase(Locale.ROOT)
            .replace(unsafeCharacters, "_")
            .replace(repeatedSeparators, "_")
            .trim('_', '-')
            .take(64)
            .trimEnd('_', '-')
        return safe.ifBlank { "app" }
    }

    fun timestamp(timeMillis: Long): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(timeMillis))

    /**
     * The first file uses the requested exact name. If it already exists, a numbered suffix is
     * added before .apk; the supplied existence check is also used by the exporter before writing.
     */
    fun uniqueDisplayName(
        appName: String,
        timeMillis: Long,
        alreadyExists: (String) -> Boolean,
    ): String {
        val base = "${sanitizeAppName(appName)}_${timestamp(timeMillis)}"
        var candidate = "$base.apk"
        var suffix = 1
        while (alreadyExists(candidate)) {
            candidate = "${base}_$suffix.apk"
            suffix++
        }
        return candidate
    }
}
