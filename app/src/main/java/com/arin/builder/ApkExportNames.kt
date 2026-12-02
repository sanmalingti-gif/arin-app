package com.arin.builder

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Filename construction kept separate so timestamp and collision rules can be tested directly. */
object ApkExportNames {
    private val unsafeCharacters = Regex("[^A-Za-z0-9._-]+")

    fun sanitizeAppName(appName: String): String {
        val safe = appName.trim()
            .replace(unsafeCharacters, "_")
            .trim('.', '_', '-', ' ')
            .lowercase(Locale.US)
        return safe.ifBlank { "app" }
    }

    /** Collision zero is the required name; later collisions get a suffix without overwriting. */
    fun fileName(appName: String, completionTimeMillis: Long, collision: Int = 0): String {
        val time = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).apply {
            timeZone = TimeZone.getDefault()
        }.format(Date(completionTimeMillis))
        val suffix = if (collision <= 0) "" else "_$collision"
        return "${sanitizeAppName(appName)}_${time}${suffix}.apk"
    }
}
