package com.arin.builder

import org.junit.Assert.assertEquals
import org.junit.Test

class ApkInstallerExportOrderTest {
    @Test fun installCallbackRunsOnlyAfterExportHasReturned() {
        val actions = mutableListOf<String>()
        ApkInstaller.exportBeforeInstall(
            export = {
                actions += "phone Downloads export verified"
                "exported APK"
            },
            install = { apk ->
                actions += "ADB/install attempt using $apk"
            },
        )
        assertEquals(
            listOf("phone Downloads export verified", "ADB/install attempt using exported APK"),
            actions,
        )
    }
}
