package dev.appstore.client

import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume

/** SKIPPED = an update exists, but the user chose to skip that version. */
enum class AppState { NOT_INSTALLED, UPDATE, SKIPPED, INSTALLED, INCOMPATIBLE, UNAVAILABLE }

data class AppItem(
    val app: StoreApp,
    val installedCode: Long?,
    val installedName: String?,
    /** Highest version code the user skipped for this app, or null. */
    val skippedCode: Long? = null,
) {
    val state: AppState = when {
        app.latest == null && app.newest != null -> AppState.INCOMPATIBLE
        app.latest == null -> AppState.UNAVAILABLE
        installedCode == null -> AppState.NOT_INSTALLED
        app.latest.versionCode > installedCode && skippedCode != null && app.latest.versionCode <= skippedCode -> AppState.SKIPPED
        app.latest.versionCode > installedCode -> AppState.UPDATE
        else -> AppState.INSTALLED
    }
}

/** Progress of one queued app: [fraction] null = waiting or indeterminate. */
data class Progress(val label: String, val fraction: Float?)

/** Support apps that must go in before the apps the user picked. */
data class SupportPrompt(val targets: List<StoreApp>, val support: List<StoreApp>, val queue: List<StoreApp>)

data class UiState(
    val configured: Boolean = BuildConfig.STORE_URL.isNotBlank(),
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val error: String? = null,
    val items: List<AppItem> = emptyList(),
    val progress: Map<String, Progress> = emptyMap(),
    val supportPrompt: SupportPrompt? = null,
    val needsInstallPermission: Boolean = false,
    /** Show apps that can't run on this device (hidden by default). */
    val showIncompatible: Boolean = false,
    val device: Device? = null,
    /** The name the admin gave this phone, e.g. "Kalai's Pixel". */
    val deviceName: String? = null,
) {
    val incompatible get() = items.filter { it.state == AppState.INCOMPATIBLE || it.state == AppState.UNAVAILABLE }
    val updates get() = items.filter { it.state == AppState.UPDATE }
    fun item(pkg: String) = items.firstOrNull { it.app.packageName == pkg }
    fun nameOf(pkg: String) = item(pkg)?.app?.name ?: pkg
}

class StoreViewModel(app: Application) : AndroidViewModel(app) {

    private val device = Device.detect(app)
    private val api = StoreApi(BuildConfig.STORE_URL.trimEnd('/'), BuildConfig.ACCESS_CLIENT_ID, BuildConfig.ACCESS_CLIENT_SECRET, device)
    private val pm: PackageManager = app.packageManager
    private val installLock = Mutex()

    private val _state = MutableStateFlow(UiState(device = device))
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val _messages = Channel<String>(Channel.BUFFERED)
    val messages = _messages.receiveAsFlow()

    private var storeApps: List<StoreApp> = emptyList()

    /** Skipped updates, per package: the version code skipped. A newer version shows as an update again. */
    private val skips = app.getSharedPreferences("skipped_updates", android.content.Context.MODE_PRIVATE)

    init { refresh(initial = true) }

    private var lastRefreshAt = 0L

    /** Reloads the list only when it is older than [STALE_MS]: coming back to the app doesn't hit the network. */
    fun refreshIfStale() {
        if (System.currentTimeMillis() - lastRefreshAt > STALE_MS && _state.value.progress.isEmpty()) refresh()
    }

    fun refresh(initial: Boolean = false) {
        if (!_state.value.configured) { _state.update { it.copy(loading = false) }; return }
        lastRefreshAt = System.currentTimeMillis()
        _state.update { it.copy(refreshing = !initial, loading = initial && it.items.isEmpty()) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                registerIfNeeded()
                runCatching { api.listApps() }
            }
            _state.update { it.copy(deviceName = api.deviceName) }
            result.onSuccess { list ->
                storeApps = list
                _state.update { it.copy(items = buildItems(), error = null, loading = false, refreshing = false) }
            }.onFailure { e ->
                _state.update { it.copy(error = e.message ?: "Couldn't reach the store", loading = false, refreshing = false) }
            }
        }
    }

    /** Re-reads installed versions (after an install, or when the app comes back to the front). */
    fun recheckInstalled() {
        _state.update { it.copy(items = buildItems(), needsInstallPermission = false) }
    }

    private fun buildItems() = storeApps.map {
        AppItem(it, installedCode(it.packageName), installedName(it.packageName), skips.getLong(it.packageName, -1).takeIf { c -> c >= 0 })
    }

    fun skipUpdate(app: StoreApp) {
        val code = app.latest?.versionCode ?: return
        skips.edit().putLong(app.packageName, code).apply()
        _state.update { it.copy(items = buildItems()) }
        _messages.trySend("${app.name} ${app.latest.versionName} skipped")
    }

    fun unskipUpdate(app: StoreApp) {
        skips.edit().remove(app.packageName).apply()
        _state.update { it.copy(items = buildItems()) }
    }

    private fun installedCode(pkg: String): Long? = try {
        val info = pm.getPackageInfo(pkg, 0)
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else @Suppress("DEPRECATION") info.versionCode.toLong()
    } catch (_: PackageManager.NameNotFoundException) { null }

    private fun installedName(pkg: String): String? =
        runCatching { pm.getPackageInfo(pkg, 0).versionName }.getOrNull()

    /** Support apps [app] needs that are not installed, deepest first. */
    private fun missingSupport(app: StoreApp, seen: MutableSet<String> = mutableSetOf()): List<StoreApp> {
        val out = mutableListOf<StoreApp>()
        for (pkg in app.support) {
            if (!seen.add(pkg)) continue
            val dep = storeApps.firstOrNull { it.packageName == pkg } ?: continue
            out += missingSupport(dep, seen)
            if (installedCode(pkg) == null) out += dep
        }
        return out
    }

    fun install(app: StoreApp) = request(listOf(app))

    fun updateAll() = request(_state.value.updates.map { it.app })

    private fun request(targets: List<StoreApp>) {
        if (targets.isEmpty()) return
        if (!pm.canRequestPackageInstalls()) {
            _state.update { it.copy(needsInstallPermission = true) }
            return
        }
        val seen = mutableSetOf<String>()
        val queue = mutableListOf<StoreApp>()
        val support = mutableListOf<StoreApp>()
        for (t in targets) {
            for (dep in missingSupport(t)) if (seen.add(dep.packageName)) { queue += dep; support += dep }
            if (seen.add(t.packageName)) queue += t
        }
        val blocked = queue.filter { it.latest == null }
        if (blocked.isNotEmpty()) {
            _messages.trySend(blocked.joinToString("; ") { "${it.name}: ${it.incompatibleReason ?: "no version for this device"}" })
            return
        }
        if (support.isEmpty()) run(queue)
        else _state.update { it.copy(supportPrompt = SupportPrompt(targets, support, queue)) }
    }

    fun confirmSupport() {
        val p = _state.value.supportPrompt ?: return
        _state.update { it.copy(supportPrompt = null) }
        run(p.queue)
    }

    fun dismissSupport() = _state.update { it.copy(supportPrompt = null) }

    /** Sends this phone's details to the store after install, and again only when they change. */
    private fun registerIfNeeded() {
        val ctx = getApplication<Application>()
        val report = DeviceReport.build(ctx, device)
        if (!DeviceReport.needsSending(ctx, report)) return
        runCatching { api.register(report) }.onSuccess { DeviceReport.markSent(ctx, report) }
    }

    private val iconCache = java.util.concurrent.ConcurrentHashMap<String, android.graphics.Bitmap>()

    /** Bytes used by leftover downloads and the HTTP cache (store list and logos). */
    suspend fun cacheSize(): Long = withContext(Dispatchers.IO) {
        getApplication<Application>().cacheDir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
    }

    /** Deletes leftover APK downloads and cached lists and logos. Not while something is installing. */
    fun clearCache() {
        if (_state.value.progress.isNotEmpty()) {
            _messages.trySend("Wait until the current install finishes")
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val before = cacheSize()
            val dir = getApplication<Application>().cacheDir
            // The HTTP cache is open: let it delete its own files, then start a fresh one.
            runCatching { android.net.http.HttpResponseCache.getInstalled()?.delete() }
            dir.listFiles()?.forEach { it.deleteRecursively() }
            runCatching { android.net.http.HttpResponseCache.install(java.io.File(dir, "http"), 10L * 1024 * 1024) }
            iconCache.clear()
            val freed = (before - cacheSize()).coerceAtLeast(0)
            _messages.trySend(if (freed > 0) "Cleared ${formatBytes(freed)}" else "Nothing to clear")
        }
    }

    private fun formatBytes(b: Long) = when {
        b >= 1_048_576 -> String.format(java.util.Locale.US, "%.1f MB", b / 1_048_576.0)
        b >= 1024 -> "${b / 1024} KB"
        else -> "$b bytes"
    }

    /** The store logo for [app] as a bitmap (cached), or null when it has none or it can't be drawn. */
    suspend fun storeIcon(app: StoreApp): android.graphics.Bitmap? {
        val url = app.iconUrl ?: return null
        iconCache[url]?.let { return it }
        return withContext(Dispatchers.IO) {
            runCatching {
                val (bytes, type) = api.fetchIcon(url)
                IconDecoder.decode(bytes, type, app.iconBackground, 192)
            }.getOrNull()
        }?.also { iconCache[url] = it }
    }

    fun toggleIncompatible() = _state.update { it.copy(showIncompatible = !it.showIncompatible) }

    fun dismissInstallPermission() = _state.update { it.copy(needsInstallPermission = false) }

    private fun setProgress(pkg: String, p: Progress?) = _state.update {
        it.copy(progress = if (p == null) it.progress - pkg else it.progress + (pkg to p))
    }

    private fun run(queue: List<StoreApp>) {
        queue.forEach { setProgress(it.packageName, Progress("Waiting", null)) }
        viewModelScope.launch(Dispatchers.IO) {
            installLock.withLock {
                val failed = mutableSetOf<String>()
                var installed = 0
                for (app in queue) {
                    // An app whose support app failed is skipped.
                    val brokenDep = app.support.firstOrNull { it in failed }
                    if (brokenDep != null) {
                        failed += app.packageName
                        setProgress(app.packageName, null)
                        _messages.trySend("${app.name} skipped: ${_state.value.nameOf(brokenDep)} didn't install")
                        continue
                    }
                    val v = app.latest ?: continue
                    val file = File(getApplication<Application>().cacheDir, "${app.packageName}-${v.versionCode}.apk")
                    try {
                        setProgress(app.packageName, Progress("Downloading", 0f))
                        api.download(v.url, file) { pct -> setProgress(app.packageName, Progress("Downloading", pct / 100f)) }
                        setProgress(app.packageName, Progress("Installing", null))
                        when (val r = installAndWait(file, app.packageName)) {
                            is Installer.Result.Success -> installed++
                            is Installer.Result.Failure -> { failed += app.packageName; _messages.trySend("${app.name}: ${r.message}") }
                        }
                    } catch (e: Exception) {
                        failed += app.packageName
                        _messages.trySend("${app.name}: ${e.message}")
                    } finally {
                        file.delete()
                        setProgress(app.packageName, null)
                        _state.update { it.copy(items = buildItems()) }
                    }
                }
                if (installed > 0 && failed.isEmpty()) {
                    _messages.trySend(if (installed == 1) "${queue.last().name} is ready" else "$installed apps installed")
                }
            }
        }
    }

    companion object {
        private const val STALE_MS = 30 * 60 * 1000L
    }

    private suspend fun installAndWait(file: File, pkg: String): Installer.Result =
        suspendCancellableCoroutine { cont ->
            Installer.install(getApplication(), file, pkg) { if (cont.isActive) cont.resume(it) }
        }
}
