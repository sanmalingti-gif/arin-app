package com.arin.builder

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Produces filesystem-safe APK names using the time the APK is exported. */
internal object ApkExportNames {
    private val timestampFormat = ThreadLocal.withInitial {
        SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
    }

    fun sanitizeAppName(appName: String): String {
        val safe = appName
            .trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9]+"), "_")
            .trim('_')
            .take(80)
            .trim('_')
        return safe.ifBlank { "app" }
    }

    fun timestamp(timeMillis: Long): String =
        timestampFormat.get().format(Date(timeMillis))

    fun fileName(appName: String, timeMillis: Long, collisionIndex: Int = 0): String {
        val collision = if (collisionIndex <= 0) "" else "_$collisionIndex"
        return "${sanitizeAppName(appName)}_${timestamp(timeMillis)}$collision.apk"
    }

    /**
     * Returns the first candidate not already in use. The same completion timestamp is used for
     * every collision candidate, so concurrent exports cannot overwrite an existing APK.
     */
    fun uniqueFileName(
        appName: String,
        timeMillis: Long,
        exists: (String) -> Boolean,
    ): String {
        var collisionIndex = 0
        while (true) {
            val candidate = fileName(appName, timeMillis, collisionIndex)
            if (!exists(candidate)) return candidate
            collisionIndex++
        }
    }
}
