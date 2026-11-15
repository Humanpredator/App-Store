package dev.appstore.client

import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

data class StoreVersion(
    val id: Long,
    val versionCode: Long,
    val versionName: String,
    val size: Long,
    val minSdk: Int?,
    /** CPU types the APK has native code for; empty = runs on every CPU. */
    val abis: List<String>,
    /** phone / tv / wear / auto */
    val platforms: List<String>,
    val notes: String,
    val createdAt: Long,
    val url: String,
)

data class StoreApp(
    val packageName: String,
    val name: String,
    val description: String,
    val tags: List<String>,
    /** Support details from the admin: notes, and links (label to URL). */
    val supportNotes: String = "",
    val supportLinks: List<Pair<String, String>> = emptyList(),
    /** Variant group: apps with the same group show as one app with a variant picker. */
    val group: String,
    /** Variant name, e.g. "Clone"; null when the app has none. */
    val variant: String?,
    /** Logo URL on the store (served behind Access), or null. */
    val iconUrl: String?,
    /** Background colour for an adaptive-icon foreground, ARGB, or null. */
    val iconBackground: Int?,
    /** Packages this app needs installed (its support apps). */
    val support: List<String>,
    val isSupport: Boolean,
    /** Store apps that list this one as a support app. */
    val neededBy: List<String>,
    /** The newest version this device can run, or null when none fits. */
    val latest: StoreVersion?,
    /** The newest published version of any kind (for "needs Android 15" style messages). */
    val newest: StoreVersion?,
    /** Why no version fits this device, when [latest] is null. */
    val incompatibleReason: String?,
)

/**
 * Talks to the Cloudflare Worker, which sits behind Cloudflare Access. The phone can't do an
 * Access browser login, so it sends an Access service token. Call from a worker thread.
 */
class StoreApi(
    private val baseUrl: String,
    private val accessId: String,
    private val accessSecret: String,
    private val device: Device,
) {

    /** The name the admin gave this device, from the last list (null until named). */
    @Volatile var deviceName: String? = null
        private set

    /** Tells the store about this device (first open, and when its details change). Returns the admin's name for it. */
    fun register(report: JSONObject): String? {
        val conn = open("$baseUrl/api/devices/register")
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.useCaches = false
        conn.setRequestProperty("Content-Type", "application/json")
        conn.outputStream.use { it.write(report.toString().toByteArray()) }
        val reply = JSONObject(conn.readBody())
        return reply.optString("name").takeIf { it.isNotBlank() && it != "null" }
    }

    fun listApps(): List<StoreApp> {
        val conn = open("$baseUrl/api/apps")
        val text = conn.readBody()
        val root = JSONObject(text)
        deviceName = root.optJSONObject("device")?.optString("name")?.takeIf { it.isNotBlank() && it != "null" }
        val arr = root.getJSONArray("apps")
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val versions = o.optJSONArray("versions")?.let { a -> (0 until a.length()).map { version(a.getJSONObject(it)) } }
                ?: listOfNotNull(o.optJSONObject("latest")?.let(::version))
            val sorted = versions.sortedByDescending { it.versionCode }
            val best = sorted.firstOrNull { device.reasonAgainst(it) == null }
            StoreApp(
                packageName = o.getString("package"),
                name = o.getString("name"),
                description = o.optString("description"),
                tags = strings(o, "tags"),
                group = o.optString("group").ifEmpty { o.getString("package") },
                variant = o.optString("variant").takeIf { it.isNotBlank() && it != "null" },
                supportNotes = o.optJSONObject("info")?.optString("notes").orEmpty(),
                supportLinks = o.optJSONObject("info")?.optJSONArray("links")?.let { a ->
                    (0 until a.length()).mapNotNull { i ->
                        val l = a.optJSONObject(i) ?: return@mapNotNull null
                        val url = l.optString("url")
                        // Only web, mail and phone links are opened.
                        if (!Regex("^(https?://|mailto:|tel:)", RegexOption.IGNORE_CASE).containsMatchIn(url)) null
                        else l.optString("label").ifBlank { url } to url
                    }
                }.orEmpty(),
                iconUrl = o.optJSONObject("icon")?.optString("url")?.takeIf { it.isNotEmpty() },
                iconBackground = o.optJSONObject("icon")?.optString("background")?.takeIf { it.startsWith("#") }
                    ?.let { runCatching { java.lang.Long.parseLong(it.substring(1), 16).toInt() }.getOrNull() },
                support = strings(o, "support"),
                isSupport = o.optBoolean("isSupport"),
                neededBy = strings(o, "neededBy"),
                latest = best,
                newest = sorted.firstOrNull(),
                incompatibleReason = if (best == null) sorted.firstOrNull()?.let(device::reasonAgainst) ?: "No version uploaded" else null,
            )
        }
    }

    private fun strings(o: JSONObject, key: String): List<String> =
        o.optJSONArray(key)?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()

    private fun version(it: JSONObject) = StoreVersion(
        id = it.getLong("id"),
        versionCode = it.getLong("versionCode"),
        versionName = it.optString("versionName"),
        size = it.optLong("size"),
        minSdk = if (it.isNull("minSdk")) null else it.getInt("minSdk"),
        abis = strings(it, "abis"),
        platforms = strings(it, "platforms").ifEmpty { listOf("phone") },
        notes = it.optString("notes"),
        createdAt = it.optLong("createdAt"),
        url = it.getString("url"),
    )

    /** Downloads a logo (small) and returns its bytes and content type. */
    fun fetchIcon(url: String): Pair<ByteArray, String> {
        val conn = open(url)
        val code = conn.responseCode
        conn.accessCheck(code)
        if (code !in 200..299) throw StoreException("Logo HTTP $code")
        val type = conn.contentType.orEmpty()
        val bytes = conn.inputStream.use { it.readBytes() }
        conn.disconnect()
        return bytes to type
    }

    /** Downloads an APK to [dest], reporting progress 0..100. */
    fun download(url: String, dest: File, progress: (Int) -> Unit) {
        val conn = open(url)
        conn.useCaches = false // APKs go straight to the install file, never into the HTTP cache
        val code = conn.responseCode
        conn.accessCheck(code)
        if (code !in 200..299) throw StoreException("Download failed: HTTP $code ${conn.errorBody()}")
        val total = conn.contentLengthLong
        conn.inputStream.use { input ->
            dest.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                var done = 0L
                var last = -1
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    done += n
                    if (total > 0) {
                        val pct = (done * 100 / total).toInt()
                        if (pct != last) { last = pct; progress(pct) }
                    }
                }
            }
        }
        conn.disconnect()
    }

    private fun open(url: String): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 60_000
        conn.instanceFollowRedirects = false // an Access login redirect means the token was refused
        // Tells the store which phone this is: it remembers it for the admin page and hides apps meant for other phones.
        if (device.id.isNotEmpty()) conn.setRequestProperty("X-Device-Id", device.id)
        conn.setRequestProperty("X-Device-Model", device.model)
        conn.setRequestProperty("X-Device-Manufacturer", device.manufacturer)
        conn.setRequestProperty("X-Device-Sdk", device.sdk.toString())
        conn.setRequestProperty("X-Device-Abis", device.abis.joinToString(","))
        if (accessId.isNotEmpty()) {
            conn.setRequestProperty("CF-Access-Client-Id", accessId)
            conn.setRequestProperty("CF-Access-Client-Secret", accessSecret)
        }
        return conn
    }

    private fun HttpURLConnection.readBody(): String {
        val code = responseCode
        accessCheck(code)
        if (code !in 200..299) throw StoreException("Store error $code: ${errorBody()}")
        return inputStream.bufferedReader().use { it.readText() }.also { disconnect() }
    }

    private fun HttpURLConnection.accessCheck(code: Int) {
        val toAccess = getHeaderField("Location")?.contains("cloudflareaccess.com") == true
        if ((code in 300..399 && toAccess) || code == 401 || code == 403 && getHeaderField("cf-access-domain") != null) {
            throw StoreException("Cloudflare Access refused the app. Check the service token in this build and that the Access policy allows it (Service Auth).")
        }
    }

    private fun HttpURLConnection.errorBody(): String =
        runCatching { JSONObject(errorStream.bufferedReader().use { it.readText() }).optString("error") }.getOrDefault("")
}

class StoreException(message: String) : Exception(message)
