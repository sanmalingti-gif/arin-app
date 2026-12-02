package com.arin.builder

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Creates filesystem-safe APK filenames using the time the APK is exported. */
object ApkExportNames {
    private val unsafeCharacters = Regex("[^A-Za-z0-9._-]+")

    fun sanitizeAppName(name: String): String {
        val sanitized = name.trim()
            .replace(unsafeCharacters, "_")
            .trim('.', '_', '-', ' ')
            .take(80)
        return sanitized.ifBlank { "app" }
    }

    fun timestamp(timeMillis: Long): String =
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(timeMillis))

    /** Collision suffixes are added before .apk, for example name_1.apk. */
    fun fileName(appName: String, timeMillis: Long, collisionIndex: Int = 0): String {
        val suffix = if (collisionIndex <= 0) "" else "_$collisionIndex"
        return "${sanitizeAppName(appName)}_${timestamp(timeMillis)}$suffix.apk"
    }
}
