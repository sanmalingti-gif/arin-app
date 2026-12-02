package com.arin.builder

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Creates filesystem-safe APK filenames and avoids overwriting names already in use. */
internal object ApkExportNames {
    private val unsafeCharacters = Regex("[^a-z0-9._-]+")

    fun sanitizeAppName(appName: String): String {
        val safe = appName
            .trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("\\s+"), "_")
            .replace(unsafeCharacters, "_")
            .trim('.', '_', '-')
            .take(80)
            .trim('.', '_', '-')
        return safe.ifBlank { "app" }
    }

    fun timestamp(timeMillis: Long, timeZone: TimeZone = TimeZone.getDefault()): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).apply {
            this.timeZone = timeZone
        }.format(Date(timeMillis))

    fun fileName(appName: String, timeMillis: Long, collisionNumber: Int = 0): String {
        val suffix = if (collisionNumber <= 0) "" else "_$collisionNumber"
        return "${sanitizeAppName(appName)}_${timestamp(timeMillis)}$suffix.apk"
    }

    fun uniqueFileName(
        appName: String,
        timeMillis: Long,
        existingNames: Set<String>,
    ): String {
        var collisionNumber = 0
        while (true) {
            val candidate = fileName(appName, timeMillis, collisionNumber)
            if (candidate !in existingNames) return candidate
            collisionNumber++
        }
    }
}
