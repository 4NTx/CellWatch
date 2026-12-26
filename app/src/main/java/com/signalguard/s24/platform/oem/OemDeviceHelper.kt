package com.signalguard.s24.platform.oem

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

/**
 * OEM detection helpers and safe settings intent builders for vendor-specific
 * background execution and permission screens (Xiaomi / Redmi / POCO HyperOS & MIUI).
 */
object OemDeviceHelper {

    private val XIAOMI_IDENTIFIERS = setOf("xiaomi", "redmi", "poco")

    fun isXiaomiFamily(
        manufacturer: String? = Build.MANUFACTURER,
        brand: String? = Build.BRAND
    ): Boolean {
        val mfg = manufacturer?.trim()?.lowercase().orEmpty()
        val brd = brand?.trim()?.lowercase().orEmpty()
        return mfg in XIAOMI_IDENTIFIERS || brd in XIAOMI_IDENTIFIERS
    }

    fun isSamsung(manufacturer: String? = Build.MANUFACTURER): Boolean {
        return manufacturer?.trim()?.lowercase() == "samsung"
    }

    fun createXiaomiAutostartIntents(packageName: String): Array<Intent> {
        return arrayOf(
            Intent().setComponent(
                ComponentName(
                    "com.miui.securitycenter",
                    "com.miui.permcenter.autostart.AutoStartManagementActivity"
                )
            ),
            Intent("miui.intent.action.OP_AUTO_START"),
            createAppDetailsIntent(packageName)
        )
    }

    fun createXiaomiBatterySaverIntents(packageName: String, appLabel: String): Array<Intent> {
        return arrayOf(
            Intent()
                .setComponent(
                    ComponentName(
                        "com.miui.powerkeeper",
                        "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"
                    )
                )
                .putExtra("package_name", packageName)
                .putExtra("package_label", appLabel),
            Intent().setComponent(
                ComponentName(
                    "com.miui.securitycenter",
                    "com.miui.powercenter.PowerSettings"
                )
            ),
            createAppDetailsIntent(packageName)
        )
    }

    fun createXiaomiOtherPermissionsIntents(packageName: String): Array<Intent> {
        return arrayOf(
            Intent("miui.intent.action.APP_PERM_EDITOR")
                .setClassName(
                    "com.miui.securitycenter",
                    "com.miui.permcenter.permissions.PermissionsEditorActivity"
                )
                .putExtra("extra_pkgname", packageName),
            createAppDetailsIntent(packageName)
        )
    }

    private fun createAppDetailsIntent(packageName: String): Intent {
        return Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:$packageName")
        )
    }
}
