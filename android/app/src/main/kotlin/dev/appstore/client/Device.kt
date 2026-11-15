package dev.appstore.client

import android.app.UiModeManager
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build

/** What this device can run: its CPU types, Android version and kind of device. */
class Device(
    val abis: List<String>,
    val sdk: Int,
    val platform: String,
    /** e.g. "Pixel 9a": the store can limit an app to chosen phone models. */
    val model: String = Build.MODEL,
    val manufacturer: String = Build.MANUFACTURER,
    /** This install's registered id (see [DeviceReport]); the store limits apps to chosen devices by it. */
    val id: String = "",
) {
    /** Why [v] can't run here, or null when it can. */
    fun reasonAgainst(v: StoreVersion): String? = when {
        platform !in v.platforms -> "Made for ${v.platforms.joinToString { platformName(it) }}"
        (v.minSdk ?: 0) > sdk -> "Needs Android ${androidName(v.minSdk ?: 0)}"
        v.abis.isNotEmpty() && v.abis.none { it in abis } -> "Not built for this CPU (${v.abis.joinToString()})"
        else -> null
    }

    companion object {
        fun detect(context: Context): Device {
            val pm = context.packageManager
            val ui = context.getSystemService(UiModeManager::class.java)?.currentModeType
            val platform = when {
                ui == Configuration.UI_MODE_TYPE_TELEVISION || pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK) -> "tv"
                ui == Configuration.UI_MODE_TYPE_WATCH || pm.hasSystemFeature(PackageManager.FEATURE_WATCH) -> "wear"
                ui == Configuration.UI_MODE_TYPE_CAR || pm.hasSystemFeature(PackageManager.FEATURE_AUTOMOTIVE) -> "auto"
                else -> "phone"
            }
            return Device(Build.SUPPORTED_ABIS.toList(), Build.VERSION.SDK_INT, platform, id = DeviceReport.id(context))
        }

        fun platformName(p: String) = when (p) {
            "phone" -> "phones"
            "tv" -> "Android TV"
            "wear" -> "Wear OS"
            "auto" -> "Android Automotive"
            else -> p
        }

        fun androidName(api: Int) = when (api) {
            21 -> "5.0"; 22 -> "5.1"; 23 -> "6"; 24 -> "7.0"; 25 -> "7.1"; 26 -> "8.0"; 27 -> "8.1"; 28 -> "9"
            29 -> "10"; 30 -> "11"; 31 -> "12"; 32 -> "12L"; 33 -> "13"; 34 -> "14"; 35 -> "15"; 36 -> "16"; 37 -> "17"
            else -> "API $api"
        } + "+"
    }
}
