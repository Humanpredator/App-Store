package dev.appstore.client

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Environment
import android.os.StatFs
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

/**
 * What the phone tells the store about itself, so the admin page can name it, limit apps to it and check
 * which apps can run on it. Sent once after install, and again only when something changes.
 */
object DeviceReport {
    private const val PREFS = "device"
    private const val KEY_ID = "id"
    private const val KEY_SENT = "sentHash"
    private const val KEY_SENT_AT = "sentAt"
    private const val RESEND_MS = 7L * 24 * 60 * 60 * 1000 // refresh "last seen" details weekly at most

    /** A random id made once per install; it never contains anything about the user. */
    fun id(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getString(KEY_ID, null) ?: UUID.randomUUID().toString().also { prefs.edit().putString(KEY_ID, it).apply() }
    }

    fun build(context: Context, device: Device): JSONObject {
        val am = context.getSystemService(ActivityManager::class.java)
        val mem = ActivityManager.MemoryInfo().also { am?.getMemoryInfo(it) }
        val dm = context.resources.displayMetrics
        val storage = runCatching { StatFs(Environment.getDataDirectory().path).totalBytes }.getOrDefault(0L)
        val appVersion = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull()
        val details = JSONObject().apply {
            put("brand", Build.BRAND)
            put("device", Build.DEVICE)
            put("product", Build.PRODUCT)
            put("hardware", Build.HARDWARE)
            put("board", Build.BOARD)
            if (Build.VERSION.SDK_INT >= 31) {
                put("socManufacturer", Build.SOC_MANUFACTURER)
                put("socModel", Build.SOC_MODEL)
            }
            put("androidVersion", Build.VERSION.RELEASE)
            put("securityPatch", Build.VERSION.SECURITY_PATCH)
            put("abis32", JSONArray(Build.SUPPORTED_32_BIT_ABIS.toList()))
            put("abis64", JSONArray(Build.SUPPORTED_64_BIT_ABIS.toList()))
            put("screen", "${maxOf(dm.widthPixels, dm.heightPixels)}x${minOf(dm.widthPixels, dm.heightPixels)}")
            put("densityDpi", dm.densityDpi)
            put("ramMb", mem.totalMem / (1024 * 1024))
            put("storageGb", storage / (1000L * 1000 * 1000))
            put("glEs", am?.deviceConfigurationInfo?.glEsVersion)
            put("locale", Locale.getDefault().toLanguageTag())
        }
        return JSONObject().apply {
            put("id", id(context))
            put("model", Build.MODEL)
            put("manufacturer", Build.MANUFACTURER)
            put("sdk", Build.VERSION.SDK_INT)
            put("abis", JSONArray(device.abis))
            put("platform", device.platform)
            put("appVersion", appVersion)
            put("details", details)
        }
    }

    /** True when this report differs from the last one sent, or the last send was over a week ago. */
    fun needsSending(context: Context, report: JSONObject): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.getInt(KEY_SENT, 0) != report.toString().hashCode() ||
            System.currentTimeMillis() - prefs.getLong(KEY_SENT_AT, 0) > RESEND_MS
    }

    fun markSent(context: Context, report: JSONObject) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putInt(KEY_SENT, report.toString().hashCode())
            .putLong(KEY_SENT_AT, System.currentTimeMillis())
            .apply()
    }
}
