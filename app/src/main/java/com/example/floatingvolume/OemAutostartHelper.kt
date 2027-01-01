package com.example.floatingvolume

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

/**
 * India-focused OEM autostart / background-survival intent helper.
 * Every target package is declared in AndroidManifest.xml <queries> for Android 11–16 visibility.
 */
object OemAutostartHelper {

    enum class OemFamily(val displayName: String, val steps: String) {
        XIAOMI(
            "Xiaomi / Redmi / POCO (HyperOS / MIUI)",
            "Autostart ON -> Battery Saver: No Restrictions -> Lock in Recents -> Exempt from Game Turbo."
        ),
        OPPO_ONEPLUS(
            "Oppo / Realme / OnePlus (ColorOS / OxygenOS)",
            "Battery Usage -> Allow Background Activity + Auto-Launch -> Turn off Pause if unused."
        ),
        VIVO(
            "Vivo / iQOO (OriginOS / FuntouchOS)",
            "Battery -> Background Power Consumption: High Background Power -> Autostart ON."
        ),
        SAMSUNG(
            "Samsung (One UI)",
            "Battery -> Unrestricted -> Add Ferrite to Never Sleeping Apps."
        ),
        TRANSSION(
            "Tecno / Infinix / Itel (HiOS / XOS)",
            "Phone Master -> Auto-Start Management ON -> Battery Optimization: Don't Optimize."
        ),
        HONOR(
            "Honor (MagicOS)",
            "System Manager -> App Launch -> Manage Manually (Auto-launch, Secondary launch, Run in background)."
        ),
        STOCK(
            "Android Battery Settings",
            "App Info -> App Battery Usage -> Unrestricted."
        )
    }

    fun detectFamily(manufacturer: String = Build.MANUFACTURER.orEmpty(), brand: String = Build.BRAND.orEmpty()): OemFamily {
        val id = "$manufacturer $brand".lowercase()
        return when {
            id.contains("xiaomi") || id.contains("redmi") || id.contains("poco") -> OemFamily.XIAOMI
            id.contains("oppo") || id.contains("realme") || id.contains("oneplus") -> OemFamily.OPPO_ONEPLUS
            id.contains("vivo") || id.contains("iqoo") -> OemFamily.VIVO
            id.contains("samsung") -> OemFamily.SAMSUNG
            id.contains("honor") -> OemFamily.HONOR
            id.contains("tecno") || id.contains("infinix") || id.contains("itel") || id.contains("transsion") -> OemFamily.TRANSSION
            else -> OemFamily.STOCK
        }
    }

    fun candidateIntents(packageName: String, family: OemFamily = detectFamily()): List<Intent> {
        val list = ArrayList<Intent>()
        when (family) {
            OemFamily.XIAOMI -> {
                list.add(Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")))
                list.add(Intent().setComponent(ComponentName("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity")))
            }
            OemFamily.OPPO_ONEPLUS -> {
                list.add(Intent().setComponent(ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")))
                list.add(Intent().setComponent(ComponentName("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity")))
                list.add(Intent().setComponent(ComponentName("com.coloros.oppoguardelf", "com.coloros.oppoguardelf.powerusage.fuelgaue.PowerUsageModelActivity")))
            }
            OemFamily.VIVO -> {
                list.add(Intent().setComponent(ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity")))
                list.add(Intent().setComponent(ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity")))
            }
            OemFamily.SAMSUNG -> {
                list.add(Intent().setComponent(ComponentName("com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity")))
                list.add(Intent().setComponent(ComponentName("com.samsung.android.sm", "com.samsung.android.sm.ui.battery.BatteryActivity")))
            }
            OemFamily.TRANSSION -> {
                list.add(Intent().setComponent(ComponentName("com.transsion.phonemanager", "com.transsion.phonemanager.autostart.AutoStartManagementActivity")))
                list.add(Intent().setComponent(ComponentName("com.transsion.phonemaster", "com.transsion.phonemaster.com.activity.MainActivity")))
            }
            OemFamily.HONOR -> {
                list.add(Intent().setComponent(ComponentName("com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity")))
                list.add(Intent().setComponent(ComponentName("com.hihonor.systemmanager", "com.hihonor.systemmanager.optimize.process.ProtectActivity")))
                list.add(Intent().setComponent(ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity")))
            }
            OemFamily.STOCK -> {
                list.add(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
        list.add(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        return list
    }

    fun resolveFirstSupportedIntent(context: android.content.Context, family: OemFamily = detectFamily()): Intent? {
        val pm = context.packageManager
        return candidateIntents(context.packageName, family).firstOrNull { candidate ->
            runCatching { candidate.resolveActivity(pm) != null }.getOrDefault(false)
        }
    }
}
