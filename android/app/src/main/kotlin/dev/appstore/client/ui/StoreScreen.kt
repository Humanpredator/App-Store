@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package dev.appstore.client.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.launch
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.appstore.client.AppItem
import dev.appstore.client.AppState
import dev.appstore.client.Device
import dev.appstore.client.Progress
import dev.appstore.client.StoreViewModel
import dev.appstore.client.UiState

private enum class Filter(val label: String) { ALL("All"), UPDATES("Updates"), INSTALLED("Installed"), SUPPORT("Support") }

@Composable
fun StoreScreen(vm: StoreViewModel = viewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    val context = LocalContext.current
    var filter by rememberSaveable { mutableStateOf(Filter.ALL) }
    var detailsPkg by rememberSaveable { mutableStateOf<String?>(null) }
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    var menuOpen by remember { mutableStateOf(false) }
    var helpOpen by rememberSaveable { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    var cacheBytes by remember { mutableStateOf(0L) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()

    LaunchedEffect(Unit) { vm.messages.collect { snackbar.showSnackbar(it) } }
    LifecycleResumeEffect(Unit) {
        vm.recheckInstalled() // local only: reads installed versions
        vm.refreshIfStale()   // network only when the list is over 30 minutes old
        onPauseOrDispose { }
    }

    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        topBar = {
            LargeTopAppBar(
                title = { Text("App Store") },
                actions = {
                    IconButton(onClick = { vm.refresh() }) { Icon(Icons.Default.Refresh, contentDescription = "Refresh") }
                    IconButton(onClick = { menuOpen = true }) { Icon(Icons.Default.MoreVert, contentDescription = "More") }
                    androidx.compose.material3.DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        androidx.compose.material3.DropdownMenuItem(
                            text = { Text("Help & support") },
                            leadingIcon = { Icon(Icons.Default.Info, null) },
                            onClick = { menuOpen = false; helpOpen = true },
                        )
                        androidx.compose.material3.DropdownMenuItem(
                            text = { Text("Clear downloads & cache") },
                            leadingIcon = { Icon(Icons.Default.Delete, null) },
                            onClick = {
                                menuOpen = false
                                scope.launch { cacheBytes = vm.cacheSize(); confirmClear = true }
                            },
                        )
                    }
                },
                scrollBehavior = scroll,
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            when {
                !state.configured -> Message(Icons.Default.Info, "Store not set up",
                    "This build has no store address. Set store.url in android/local.properties and rebuild.")
                state.loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                state.error != null && state.items.isEmpty() -> Message(Icons.Default.Warning, "Can't reach the store",
                    state.error ?: "", action = "Try again") { vm.refresh() }
                else -> PullToRefreshBox(isRefreshing = state.refreshing, onRefresh = { vm.refresh() }) {
                    StoreList(state, filter, onFilter = { filter = it }, vm = vm, onOpenDetails = { detailsPkg = it })
                }
            }
        }
    }

    detailsPkg?.let { pkg ->
        state.item(pkg)?.let { item -> DetailsSheet(item, state, vm, onDismiss = { detailsPkg = null }, onSelectVariant = { detailsPkg = it }) }
    }

    state.supportPrompt?.let { p ->
        AlertDialog(
            onDismissRequest = vm::dismissSupport,
            icon = { Icon(Icons.Default.Build, null) },
            title = { Text("Support apps needed") },
            text = {
                Column {
                    Text("${p.targets.joinToString { it.name }} needs these apps to work. They'll be installed first:")
                    Spacer(Modifier.height(12.dp))
                    p.support.forEach { Text("•  ${it.name}", fontWeight = FontWeight.Medium) }
                }
            },
            confirmButton = { Button(onClick = vm::confirmSupport) { Text("Install all") } },
            dismissButton = { TextButton(onClick = vm::dismissSupport) { Text("Cancel") } },
        )
    }

    if (helpOpen) {
        HelpScreen(
            state = state,
            onClearCache = { scope.launch { cacheBytes = vm.cacheSize(); confirmClear = true } },
            onClose = { helpOpen = false },
        )
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            icon = { Icon(Icons.Default.Delete, null) },
            title = { Text("Clear downloads & cache?") },
            text = {
                Text("Frees ${formatSize(cacheBytes).let { if (it == "?") "0 KB" else it }}: leftover APK downloads, and the saved store list and logos. " +
                    "Your installed apps and skipped updates are not touched. The store list downloads again next time.")
            },
            confirmButton = { Button(onClick = { confirmClear = false; vm.clearCache() }) { Text("Clear") } },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } },
        )
    }

    if (state.needsInstallPermission) {
        AlertDialog(
            onDismissRequest = vm::dismissInstallPermission,
            icon = { Icon(Icons.Default.Info, null) },
            title = { Text("Allow app installs") },
            text = { Text("Android needs your permission for App Store to install apps. Turn on \"Allow from this source\", then come back.") },
            confirmButton = {
                Button(onClick = {
                    vm.dismissInstallPermission()
                    context.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")))
                }) { Text("Open settings") }
            },
            dismissButton = { TextButton(onClick = vm::dismissInstallPermission) { Text("Not now") } },
        )
    }
}

@Composable
private fun StoreList(
    state: UiState,
    filter: Filter,
    onFilter: (Filter) -> Unit,
    vm: StoreViewModel,
    onOpenDetails: (String) -> Unit,
) {
    val visible = if (state.showIncompatible) state.items
        else state.items.filter { it.state != AppState.INCOMPATIBLE && it.state != AppState.UNAVAILABLE }
    val hiddenCount = state.items.size - visible.size
    var query by rememberSaveable { mutableStateOf("") }
    var tag by rememberSaveable { mutableStateOf<String?>(null) }
    val allTags = remember(state.items) { state.items.flatMap { it.app.tags }.distinct().sortedBy { it.lowercase() } }
    val q = query.trim().lowercase()
    // Search matches name, package name or variant; the tag chip keeps apps with that tag.
    fun AppItem.matches() = (q.isEmpty() || app.name.lowercase().contains(q) || app.packageName.lowercase().contains(q) ||
        (app.variant?.lowercase()?.contains(q) == true)) && (tag == null || tag in app.tags)
    val shown = when (filter) {
        Filter.ALL -> visible
        Filter.UPDATES -> state.updates
        Filter.INSTALLED -> visible.filter { it.installedCode != null }
        Filter.SUPPORT -> visible.filter { it.app.isSupport }
    }.filter { it.matches() }
    val main = shown.filter { !it.app.isSupport }
    val support = shown.filter { it.app.isSupport }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 32.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item { UpdatesBanner(state, vm) }
        item {
            androidx.compose.material3.OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                placeholder = { Text("Search by name or package") },
                leadingIcon = { Icon(Icons.Default.Search, null) },
                trailingIcon = {
                    if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(Icons.Default.Clear, "Clear search") }
                },
                shape = RoundedCornerShape(16.dp),
            )
        }
        item {
            // Two compact dropdowns: status and tag.
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                val statusLabel = { f: Filter ->
                    if (f == Filter.UPDATES && state.updates.isNotEmpty()) "${f.label} (${state.updates.size})" else f.label
                }
                FilterDropdown(
                    title = "Status",
                    current = statusLabel(filter),
                    active = filter != Filter.ALL,
                    options = Filter.entries.map { statusLabel(it) to (it == filter) },
                    onPick = { i -> onFilter(Filter.entries[i]) },
                    modifier = Modifier.weight(1f),
                )
                FilterDropdown(
                    title = "Tag",
                    current = tag ?: "All tags",
                    active = tag != null,
                    options = listOf("All tags" to (tag == null)) + allTags.map { it to (it == tag) },
                    onPick = { i -> tag = if (i == 0) null else allTags[i - 1] },
                    modifier = Modifier.weight(1f),
                    enabled = allTags.isNotEmpty(),
                )
            }
        }
        if (shown.isEmpty()) {
            item {
                Text(
                    if (q.isNotEmpty() || tag != null) "No apps match${if (q.isNotEmpty()) " \"$query\"" else ""}${tag?.let { " in #$it" } ?: ""}."
                    else when (filter) {
                        Filter.UPDATES -> "Everything is up to date."
                        Filter.INSTALLED -> "None of the store's apps are installed yet."
                        Filter.SUPPORT -> "No support apps in the store."
                        Filter.ALL -> "The store is empty. Add apps from the admin page."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 24.dp),
                )
            }
        }
        if (main.isNotEmpty() && filter != Filter.SUPPORT) {
            if (support.isNotEmpty()) item { SectionHeader("Apps") }
            items(main.groupedByVariant(), key = { it.first().app.group }) { GroupCard(it, state, vm, onOpenDetails) }
        }
        if (support.isNotEmpty()) {
            if (main.isNotEmpty() || filter == Filter.ALL) item { SectionHeader("Support apps") }
            items(support.groupedByVariant(), key = { it.first().app.group }) { GroupCard(it, state, vm, onOpenDetails) }
        }
        if (hiddenCount > 0 || state.showIncompatible) {
            item { IncompatibleFooter(state, hiddenCount, vm) }
        }
    }
}

@Composable
private fun IncompatibleFooter(state: UiState, hiddenCount: Int, vm: StoreViewModel) {
    val d = state.device
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                if (state.showIncompatible) "Showing apps for other devices"
                else "$hiddenCount app${if (hiddenCount == 1) "" else "s"} hidden: not for this device",
                style = MaterialTheme.typography.bodyMedium,
            )
            if (d != null) Text(
                "This device: ${state.deviceName?.let { "$it · " } ?: ""}${d.abis.firstOrNull() ?: "?"} · Android ${androidName(d.sdk).removeSuffix("+")} · ${Device.platformName(d.platform)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        TextButton(onClick = vm::toggleIncompatible) { Text(if (state.showIncompatible) "Hide" else "Show") }
    }
}

/** A labelled dropdown button; [options] are (label, selected). */
@Composable
private fun FilterDropdown(
    title: String,
    current: String,
    active: Boolean,
    options: List<Pair<String, Boolean>>,
    onPick: (Int) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        val colors = if (active) androidx.compose.material3.ButtonDefaults.outlinedButtonColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        ) else androidx.compose.material3.ButtonDefaults.outlinedButtonColors()
        OutlinedButton(
            onClick = { open = true },
            enabled = enabled,
            colors = colors,
            shape = RoundedCornerShape(12.dp),
            contentPadding = PaddingValues(start = 14.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(current, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Icon(androidx.compose.material.icons.Icons.Default.ArrowDropDown, null)
        }
        androidx.compose.material3.DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEachIndexed { i, (label, selected) ->
                androidx.compose.material3.DropdownMenuItem(
                    text = { Text(label, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal) },
                    leadingIcon = { if (selected) Icon(Icons.Default.Check, null) else Spacer(Modifier.size(24.dp)) },
                    onClick = { open = false; onPick(i) },
                )
            }
        }
    }
}

@Composable
private fun UpdatesBanner(state: UiState, vm: StoreViewModel) {
    val n = state.updates.size
    val busy = state.progress.isNotEmpty()
    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (n > 0) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
        ),
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier.fillMaxWidth().animateContentSize(),
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                if (n > 0) Icons.Default.Refresh else Icons.Default.CheckCircle, null,
                tint = if (n > 0) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    if (n > 0) "$n update${if (n == 1) "" else "s"} available" else "All apps up to date",
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    "${state.items.size} app${if (state.items.size == 1) "" else "s"} in your store",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (n > 0) Button(onClick = vm::updateAll, enabled = !busy) { Text("Update all") }
        }
    }
}

@Composable
private fun SectionHeader(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 8.dp, start = 4.dp),
    )
}

/** The group's main app first, then the other variants by name. */
private fun List<AppItem>.mainFirst(): List<AppItem> =
    sortedWith(compareBy({ it.app.packageName != it.app.group }, { (it.app.variant ?: it.app.name).lowercase() }))

/** Apps that are variants of each other (same group), each group with its main app first. */
private fun List<AppItem>.groupedByVariant(): List<List<AppItem>> = groupBy { it.app.group }.values.map { it.mainFirst() }

/**
 * One card per app; variants (e.g. Clone / Unclone) share a card that always shows the group's main app.
 * The other variants are chosen in the details sheet.
 */
@Composable
private fun GroupCard(variants: List<AppItem>, state: UiState, vm: StoreViewModel, onOpenDetails: (String) -> Unit) {
    if (variants.size == 1) { AppCard(variants[0], state, vm, onOpenDetails); return }
    val main = variants.first() // mainFirst(): the group's main app, or the first variant if it's filtered out
    AppCard(main, state, vm, onOpenDetails, title = main.app.name, variants = variants)
}

@Composable
private fun AppCard(
    item: AppItem,
    state: UiState,
    vm: StoreViewModel,
    onOpenDetails: (String) -> Unit,
    title: String = item.app.name,
    variants: List<AppItem> = emptyList(),
    onSelectVariant: (String) -> Unit = {},
) {
    val app = item.app
    val progress = state.progress[app.packageName]
    ElevatedCard(
        onClick = { onOpenDetails(app.packageName) },
        shape = RoundedCornerShape(20.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp).animateContentSize()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AppIcon(item, 52)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(
                        subtitle(item),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(8.dp))
                ActionButton(item, progress, vm)
            }
            if (item.state == AppState.UPDATE && progress == null) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = { vm.skipUpdate(app) }) { Text("Skip ${app.latest?.versionName ?: "this update"}") }
                }
            }
            val otherUpdate = variants.any { it.app.packageName != item.app.packageName && it.state == AppState.UPDATE }
            Tags(item, state, extra = if (variants.size > 1)
                listOf(Tag("${variants.size} variants" + if (otherUpdate) " · update available" else "", if (otherUpdate) TagKind.WARNING else TagKind.TAG))
                else emptyList())
            AnimatedVisibility(progress != null) {
                progress?.let { ProgressLine(it) }
            }
        }
    }
}

/** Support notes and links from the admin (website, chat, mirror, email…). */
@Composable
private fun SupportSection(app: dev.appstore.client.StoreApp) {
    if (app.supportNotes.isBlank() && app.supportLinks.isEmpty()) return
    val context = LocalContext.current
    Spacer(Modifier.height(20.dp))
    Text("Support", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
    if (app.supportNotes.isNotBlank()) {
        Spacer(Modifier.height(6.dp))
        Text(app.supportNotes, style = MaterialTheme.typography.bodyMedium)
    }
    if (app.supportLinks.isNotEmpty()) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 8.dp)) {
            app.supportLinks.forEach { (label, url) ->
                androidx.compose.material3.AssistChip(
                    onClick = { runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } },
                    label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                )
            }
        }
    }
}

@Composable
private fun VariantPicker(variants: List<AppItem>, selected: AppItem, state: UiState, onSelect: (String) -> Unit) {
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 12.dp)) {
        items(variants, key = { it.app.packageName }) { v ->
            val busy = state.progress.containsKey(v.app.packageName)
            FilterChip(
                selected = v.app.packageName == selected.app.packageName,
                onClick = { onSelect(v.app.packageName) },
                label = { Text(v.app.variant ?: v.app.name) },
                leadingIcon = when {
                    busy -> ({ CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp) })
                    v.state == AppState.UPDATE -> ({ Icon(Icons.Default.Refresh, null, Modifier.size(16.dp)) })
                    v.installedCode != null -> ({ Icon(Icons.Default.CheckCircle, null, Modifier.size(16.dp)) })
                    else -> null
                },
            )
        }
    }
}

@Composable
private fun ProgressLine(p: Progress) {
    Column(Modifier.padding(top = 12.dp)) {
        if (p.fraction != null) LinearProgressIndicator(progress = { p.fraction }, modifier = Modifier.fillMaxWidth())
        else LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        Text(
            if (p.fraction != null) "${p.label} ${(p.fraction * 100).toInt()}%" else p.label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

private fun subtitle(item: AppItem): String {
    if (item.state == AppState.INCOMPATIBLE) return item.app.incompatibleReason ?: "Not for this device"
    val v = item.app.latest ?: return "No version uploaded"
    return when (item.state) {
        AppState.UPDATE -> "${item.installedName ?: "?"} → ${v.versionName} · ${formatSize(v.size)}"
        AppState.SKIPPED -> "Installed · v${item.installedName ?: "?"} · ${v.versionName} skipped"
        AppState.INSTALLED -> "Installed · v${item.installedName ?: v.versionName}"
        AppState.INCOMPATIBLE -> item.app.incompatibleReason ?: "Not for this device"
        else -> "v${v.versionName} · ${formatSize(v.size)}"
    }
}

@Composable
private fun ActionButton(item: AppItem, progress: Progress?, vm: StoreViewModel) {
    val context = LocalContext.current
    when {
        progress != null -> CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 3.dp)
        item.state == AppState.NOT_INSTALLED -> Button(onClick = { vm.install(item.app) }) { Text("Install") }
        item.state == AppState.UPDATE -> FilledTonalButton(onClick = { vm.install(item.app) }) { Text("Update") }
        item.state == AppState.INSTALLED || item.state == AppState.SKIPPED -> {
            val launch = remember(item.app.packageName, item.installedCode) {
                context.packageManager.getLaunchIntentForPackage(item.app.packageName)
            }
            OutlinedButton(onClick = { launch?.let(context::startActivity) }, enabled = launch != null) {
                Text(if (launch != null) "Open" else "Installed")
            }
        }
        else -> OutlinedButton(onClick = {}, enabled = false) { Text("Unavailable") }
    }
}

@Composable
private fun Tags(item: AppItem, state: UiState, extra: List<Tag> = emptyList()) {
    val app = item.app
    val tags = buildList {
        addAll(extra)
        if (app.isSupport) add(Tag("Support app", TagKind.SUPPORT))
        app.variant?.let { add(Tag("Variant: $it", TagKind.INFO)) }
        app.tags.forEach { add(Tag(it, TagKind.TAG)) }
        val missing = app.support.filter { state.item(it)?.installedCode == null }
        if (app.support.isNotEmpty()) add(
            Tag("Needs " + app.support.joinToString { state.nameOf(it) },
                if (missing.isNotEmpty() && item.installedCode != null) TagKind.WARNING else TagKind.INFO),
        )
        val usersInstalled = app.neededBy.filter { state.item(it)?.installedCode != null }
        if (app.isSupport && item.installedCode == null && usersInstalled.isNotEmpty()) {
            add(Tag("Required by " + usersInstalled.joinToString { state.nameOf(it) }, TagKind.WARNING))
        }
    }
    if (tags.isEmpty()) return
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.padding(top = 12.dp),
    ) { tags.forEach { TagChip(it) } }
}

private enum class TagKind { SUPPORT, INFO, WARNING, TAG }
private data class Tag(val text: String, val kind: TagKind)

@Composable
private fun TagChip(tag: Tag) {
    val cs = MaterialTheme.colorScheme
    val (bg, fg) = when (tag.kind) {
        TagKind.SUPPORT -> cs.tertiaryContainer to cs.onTertiaryContainer
        TagKind.TAG -> cs.primaryContainer to cs.onPrimaryContainer
        TagKind.INFO -> cs.secondaryContainer to cs.onSecondaryContainer
        TagKind.WARNING -> cs.errorContainer to cs.onErrorContainer
    }
    Surface(color = bg, contentColor = fg, shape = RoundedCornerShape(8.dp)) {
        Text(tag.text, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
    }
}

@Composable
private fun AppIcon(item: AppItem, sizeDp: Int, vm: StoreViewModel = viewModel()) {
    val context = LocalContext.current
    val pkg = item.app.packageName
    val installedIcon = remember(pkg, item.installedCode) {
        if (item.installedCode == null) null
        else runCatching { context.packageManager.getApplicationIcon(pkg).toBitmap(192, 192).asImageBitmap() }.getOrNull()
    }
    // Not installed yet: the logo the store read from the APK.
    val storeIcon by androidx.compose.runtime.produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, item.app.iconUrl, installedIcon) {
        value = if (installedIcon == null) vm.storeIcon(item.app)?.asImageBitmap() else null
    }
    val icon = installedIcon ?: storeIcon
    val shape = RoundedCornerShape((sizeDp * 0.28f).dp)
    if (icon != null) {
        Image(icon, contentDescription = null, modifier = Modifier.size(sizeDp.dp).clip(shape))
    } else {
        val palette = listOf(
            MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer,
            MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer,
            MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer,
        )
        val (bg, fg) = palette[Math.floorMod(pkg.hashCode(), palette.size)]
        Box(Modifier.size(sizeDp.dp).clip(shape).background(bg), contentAlignment = Alignment.Center) {
            Text(
                item.app.name.firstOrNull()?.uppercase() ?: "?",
                color = fg,
                style = if (sizeDp > 60) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
private fun DetailsSheet(item: AppItem, state: UiState, vm: StoreViewModel, onDismiss: () -> Unit, onSelectVariant: (String) -> Unit = {}) {
    val context = LocalContext.current
    val app = item.app
    val v = app.latest
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.verticalScroll(androidx.compose.foundation.rememberScrollState())
                .padding(horizontal = 24.dp).padding(bottom = 24.dp).navigationBarsPadding(),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AppIcon(item, 72)
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(app.name, style = MaterialTheme.typography.headlineSmall)
                    Text(app.packageName, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            Tags(item, state)
            // Variants of this app (e.g. clone / unclone): choose one here; the buttons below act on it.
            val variants = state.items.filter { it.app.group == app.group }
                .mainFirst()
            if (variants.size > 1) {
                Spacer(Modifier.height(16.dp))
                Text("Choose a variant", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                VariantPicker(variants, item, state, onSelectVariant)
            }
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                Box(Modifier.weight(1f)) { ActionButtonWide(item, state.progress[app.packageName], vm) }
                if (item.installedCode != null) {
                    OutlinedButton(onClick = {
                        context.startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:${app.packageName}")))
                    }) { Text("Uninstall") }
                }
            }
            state.progress[app.packageName]?.let { ProgressLine(it) }
            if (state.progress[app.packageName] == null) when (item.state) {
                AppState.UPDATE -> TextButton(onClick = { vm.skipUpdate(app) }) { Text("Skip this update (${v?.versionName})") }
                AppState.SKIPPED -> TextButton(onClick = { vm.unskipUpdate(app) }) { Text("Don't skip ${v?.versionName}") }
                else -> Unit
            }

            SupportSection(app)
            if (app.description.isNotBlank()) {
                Spacer(Modifier.height(20.dp))
                Text(app.description, style = MaterialTheme.typography.bodyMedium)
            }
            val notes = (v ?: app.newest)?.notes.orEmpty()
            if (notes.isNotBlank()) {
                Spacer(Modifier.height(20.dp))
                Text("What's new in ${(v ?: app.newest)?.versionName}", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(6.dp))
                Text(notes, style = MaterialTheme.typography.bodyMedium)
            }
            if (item.state == AppState.INCOMPATIBLE) {
                Spacer(Modifier.height(16.dp))
                Surface(color = MaterialTheme.colorScheme.errorContainer, shape = RoundedCornerShape(12.dp)) {
                    Text(
                        "Can't install on this device: ${app.incompatibleReason}",
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(12.dp),
                    )
                }
            }

            Spacer(Modifier.height(20.dp))
            Text("Details", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.height(8.dp))
            InfoRow("Latest version", v?.let { "${it.versionName} (${it.versionCode})" } ?: "—")
            InfoRow("Installed", item.installedName?.let { "$it (${item.installedCode})" } ?: "Not installed")
            InfoRow("Download size", v?.let { formatSize(it.size) } ?: "—")
            val shownV = v ?: app.newest
            InfoRow("Requires", shownV?.minSdk?.let { "Android ${androidName(it)}" } ?: "Any Android")
            InfoRow("CPU", shownV?.abis?.takeIf { it.isNotEmpty() }?.joinToString() ?: "All CPUs")
            InfoRow("Made for", shownV?.platforms?.joinToString { Device.platformName(it) } ?: "—")

            if (app.support.isNotEmpty()) {
                Spacer(Modifier.height(20.dp))
                Text("Support apps", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                app.support.forEach { pkg ->
                    val dep = state.item(pkg)
                    DependencyRow(
                        name = state.nameOf(pkg),
                        ok = dep?.installedCode != null,
                        detail = when {
                            dep == null -> "Not in the store"
                            dep.installedCode == null -> "Not installed"
                            dep.state == AppState.UPDATE -> "Update available"
                            else -> "Installed"
                        },
                    )
                }
            }
            if (app.neededBy.isNotEmpty()) {
                Spacer(Modifier.height(20.dp))
                Text("Used by", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                app.neededBy.forEach { pkg ->
                    DependencyRow(state.nameOf(pkg), state.item(pkg)?.installedCode != null,
                        if (state.item(pkg)?.installedCode != null) "Installed" else "Not installed")
                }
            }
        }
    }
}

@Composable
private fun ActionButtonWide(item: AppItem, progress: Progress?, vm: StoreViewModel) {
    val context = LocalContext.current
    val mod = Modifier.fillMaxWidth()
    when {
        progress != null -> FilledTonalButton(onClick = {}, enabled = false, modifier = mod) { Text(progress.label + "…") }
        item.state == AppState.NOT_INSTALLED -> Button(onClick = { vm.install(item.app) }, modifier = mod) { Text("Install") }
        item.state == AppState.UPDATE -> Button(onClick = { vm.install(item.app) }, modifier = mod) { Text("Update") }
        item.state == AppState.SKIPPED -> FilledTonalButton(onClick = { vm.install(item.app) }, modifier = mod) { Text("Update anyway") }
        item.state == AppState.INSTALLED -> {
            val launch = context.packageManager.getLaunchIntentForPackage(item.app.packageName)
            FilledTonalButton(onClick = { launch?.let(context::startActivity) }, enabled = launch != null, modifier = mod) { Text("Open") }
        }
        item.state == AppState.INCOMPATIBLE -> FilledTonalButton(onClick = {}, enabled = false, modifier = mod) { Text("Not compatible") }
        else -> FilledTonalButton(onClick = {}, enabled = false, modifier = mod) { Text("Unavailable") }
    }
}

@Composable
private fun InfoRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
}

@Composable
private fun DependencyRow(name: String, ok: Boolean, detail: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(
            if (ok) Icons.Default.CheckCircle else Icons.Default.Warning, null,
            tint = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            modifier = Modifier.size(20.dp),
        )
        Spacer(Modifier.width(12.dp))
        Text(name, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
        Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Message(icon: ImageVector, title: String, body: String, action: String? = null, onAction: () -> Unit = {}) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.size(72.dp).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer),
            contentAlignment = Alignment.Center,
        ) { Icon(icon, null, tint = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.size(36.dp)) }
        Spacer(Modifier.height(16.dp))
        Text(title, style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(8.dp))
        Text(body, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (action != null) {
            Spacer(Modifier.height(20.dp))
            Button(onClick = onAction) { Text(action) }
        }
    }
}

private fun formatSize(bytes: Long) = when {
    bytes <= 0 -> "?"
    bytes >= 1_048_576 -> String.format("%.1f MB", bytes / 1_048_576.0)
    else -> "${bytes / 1024} KB"
}

private fun androidName(api: Int) = when (api) {
    21 -> "5.0"; 22 -> "5.1"; 23 -> "6"; 24 -> "7.0"; 25 -> "7.1"; 26 -> "8.0"; 27 -> "8.1"; 28 -> "9"
    29 -> "10"; 30 -> "11"; 31 -> "12"; 32 -> "12L"; 33 -> "13"; 34 -> "14"; 35 -> "15"; 36 -> "16"; 37 -> "17"
    else -> "API $api"
} + if (api in 21..37) "+" else ""
