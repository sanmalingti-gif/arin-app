package com.arin.builder

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Creates filesystem-safe Downloads names for exported APKs. */
object ApkExportNames {
    private val unsafeCharacters = Regex("[^A-Za-z0-9._-]+")
    private val repeatedSeparators = Regex("[._-]{2,}")

    fun sanitize(appName: String): String {
        val safe = appName.trim()
            .replace(unsafeCharacters, "_")
            .replace(repeatedSeparators, "_")
            .trim('.', '_', '-')
            .take(80)
            .trim('.', '_', '-')
        return safe.ifBlank { "app" }
    }

    fun fileName(
        appName: String,
        completionTimeMillis: Long = System.currentTimeMillis(),
        existingNames: Set<String> = emptySet(),
        timeZone: TimeZone = TimeZone.getDefault(),
    ): String {
        val prefix = "${sanitize(appName)}_${timestamp(completionTimeMillis, timeZone)}"
        var candidate = "$prefix.apk"
        var collision = 2
        while (candidate in existingNames) {
            candidate = "${prefix}_$collision.apk"
            collision++
        }
        return candidate
    }

    private fun timestamp(timeMillis: Long, timeZone: TimeZone): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply {
            this.timeZone = timeZone
        }.format(Date(timeMillis))
}
