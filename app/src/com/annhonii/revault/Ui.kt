@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.annhonii.revault

import java.util.Date
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.Alignment
import androidx.compose.foundation.Canvas as DrawArea
import androidx.compose.animation.core.animateFloatAsState
import android.text.format.Formatter
import android.text.format.DateUtils
import android.text.format.DateFormat
import android.content.Context
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Locale

/** Colours follow the wallpaper (Monet). */
@Composable
fun ReVaultTheme(content: @Composable () -> Unit) {
    val context = LocalContext.current
    val colors = if (isSystemInDarkTheme()) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    MaterialTheme(colorScheme = colors, content = content)
}

private fun pretty(time: String): String = runCatching {
    SimpleDateFormat("d MMM yyyy, HH:mm", Locale.getDefault())
        .format(SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).parse(time)!!)
}.getOrDefault(time)

private const val APPS = "apps"
private const val HISTORY = "history"

/** Home with one card per kind of data; each opens its own screen. */
@Composable
fun HomeScreen(app: MainActivity, pickFolder: () -> Unit) {
    var screen by rememberSaveable { mutableStateOf("") }
    var appQuery by rememberSaveable { mutableStateOf("") }
    BackHandler(enabled = screen.isNotEmpty()) { screen = "" }
    AnimatedContent(
        targetState = screen,
        transitionSpec = {
            val forward = targetState.isNotEmpty()
            (slideInHorizontally { if (forward) it else -it } + fadeIn()) togetherWith
                (slideOutHorizontally { if (forward) -it else it } + fadeOut())
        },
        label = "screen",
    ) { current ->
        val category = Category.values().find { it.id == current }
        when {
            category != null -> CategoryScreen(app, category, pickFolder) { screen = "" }
            current == APPS -> AppsScreen(app, appQuery, pickFolder) { screen = "" }
            current == HISTORY -> HistoryScreen(app, pickFolder) { screen = "" }
            else -> Overview(app, pickFolder) { target, query ->
                appQuery = query
                screen = target
            }
        }
    }
}

@Composable
private fun Page(
    app: MainActivity,
    title: String,
    onBack: (() -> Unit)?,
    pickFolder: () -> Unit,
    bottom: @Composable () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        topBar = {
            LargeTopAppBar(
                title = { Text(title) },
                navigationIcon = {
                    if (onBack != null) IconButton(onClick = onBack) {
                        Icon(painterResource(R.drawable.ic_back), "Back")
                    }
                },
                actions = { TextButton(onClick = pickFolder) { Text("Folder") } },
                scrollBehavior = scroll,
            )
        },
        bottomBar = bottom,
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            AnimatedVisibility(app.busy || app.log.isNotEmpty()) {
                Card(Modifier.fillMaxWidth().padding(16.dp).animateContentSize()) {
                    Column(Modifier.padding(16.dp)) {
                        if (app.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                        app.log.takeLast(4).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                    }
                }
            }
            content()
        }
    }
}

@Composable
private fun Overview(app: MainActivity, pickFolder: () -> Unit, open: (String, String) -> Unit) {
    var backingUpAll by remember { mutableStateOf(false) }
    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var menu by remember { mutableStateOf(false) }
    val context = LocalContext.current

    BackHandler(enabled = searching) { searching = false; query = "" }

    fun matches(vararg text: String) = query.isBlank() || text.any { it.contains(query, true) }
    val appMatches = if (query.isBlank()) 0 else
        app.apps.count { it.label.contains(query, true) || it.pkg.contains(query, true) }

    Scaffold(
        bottomBar = {
            Button(
                onClick = { if (app.folder == null) pickFolder() else backingUpAll = true },
                enabled = !app.busy,
                modifier = Modifier.fillMaxWidth().navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 12.dp).height(56.dp),
            ) {
                Icon(painterResource(R.drawable.ic_download), null)
                Spacer(Modifier.width(12.dp))
                Text(if (app.folder == null) "Choose backup folder" else "Start Backup",
                    style = MaterialTheme.typography.titleMedium)
            }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize()) {
            Decoration(Modifier.align(Alignment.TopEnd))
            LazyColumn(
                Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                item(key = "header") {
                    Row(Modifier.padding(start = 4.dp, top = 24.dp, bottom = 16.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Backup", style = MaterialTheme.typography.displaySmall,
                                fontWeight = FontWeight.Bold)
                            Text("Keep your data safe", style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        IconButton(onClick = { searching = !searching; query = "" }) {
                            Icon(painterResource(R.drawable.ic_search), "Search")
                        }
                        Box {
                            IconButton(onClick = { menu = true }) {
                                Icon(painterResource(R.drawable.ic_more), "More")
                            }
                            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                DropdownMenuItem(text = { Text("Backup folder") },
                                    onClick = { menu = false; pickFolder() })
                                DropdownMenuItem(text = { Text("History") },
                                    onClick = { menu = false; open(HISTORY, "") })
                            }
                        }
                    }
                }
                item(key = "search") {
                    AnimatedVisibility(searching) {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            label = { Text("Search") },
                            singleLine = true,
                            shape = CircleShape,
                            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                        )
                    }
                }
                item(key = "status") { Progress(app) }
                if (query.isBlank()) {
                    item(key = "last") {
                        LastCard(app.last) { open(HISTORY, "") }
                        Spacer(Modifier.height(10.dp))
                        StorageCard(app.storage.first, app.storage.second)
                    }
                    item(key = "heading") {
                        Text("What do you want to backup?", style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 4.dp, top = 24.dp, bottom = 6.dp))
                    }
                }
                if (matches("Apps", "Installed apps & data") || appMatches > 0) {
                    item(key = APPS) {
                        val subtitle = if (appMatches > 0) "$appMatches matching apps" else "Installed apps & data"
                        SectionCard("Apps", subtitle, R.drawable.ic_apps, Modifier.animateItem()) {
                            open(APPS, if (appMatches > 0) query else "")
                        }
                    }
                }
                items(Category.values().filter { matches(it.title, it.subtitle) }, key = { it.id }) { category ->
                    SectionCard(category.title, category.subtitle, category.icon, Modifier.animateItem()) {
                        open(category.id, "")
                    }
                }
            }
        }
    }

    if (backingUpAll) {
        OptionsSheet(restoring = false, isApps = true, onDismiss = { backingUpAll = false }) {
            backingUpAll = false
            app.backupAll(it)
        }
    }
}

/** The two soft shapes behind the title. */
@Composable
private fun Decoration(modifier: Modifier) {
    val color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f)
    DrawArea(modifier.size(220.dp, 130.dp)) {
        rotate(40f) {
            drawRoundRect(color, Offset(size.width * 0.28f, -size.height * 0.45f),
                Size(size.width * 0.24f, size.height * 1.25f), CornerRadius(size.width))
            drawRoundRect(color, Offset(size.width * 0.62f, -size.height * 0.1f),
                Size(size.width * 0.45f, size.height * 1.6f), CornerRadius(size.width))
        }
    }
}

@Composable
private fun Progress(app: MainActivity) {
    AnimatedVisibility(app.busy || app.log.isNotEmpty()) {
        Card(Modifier.fillMaxWidth().padding(vertical = 6.dp).animateContentSize()) {
            Column(Modifier.padding(16.dp)) {
                if (app.busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(bottom = 8.dp))
                app.log.takeLast(4).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
}

@Composable
private fun LastCard(last: LastBackup?, onClick: () -> Unit) {
    val context = LocalContext.current
    Card(onClick = onClick, shape = MaterialTheme.shapes.extraLarge, colors = tileColors()) {
        Row(Modifier.padding(24.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_check_circle), null, Modifier.size(56.dp))
            Column(Modifier.weight(1f).padding(horizontal = 24.dp)) {
                Text("Last backup", style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(last?.let { whenText(context, it.time) } ?: "No backup yet",
                    style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                Text(
                    when {
                        last == null -> "Tap Start Backup"
                        last.failed > 0 -> "${Formatter.formatShortFileSize(context, last.bytes)} · ${last.failed} failed"
                        else -> "${Formatter.formatShortFileSize(context, last.bytes)} · Successful"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(painterResource(R.drawable.ic_chevron), null)
        }
    }
}

private fun whenText(context: Context, time: Long): String =
    if (DateUtils.isToday(time)) "Today, " + DateFormat.getTimeFormat(context).format(Date(time))
    else SimpleDateFormat("d MMM, h:mm a", Locale.getDefault()).format(Date(time))

@Composable
private fun StorageCard(used: Long, total: Long) {
    val context = LocalContext.current
    val fraction by animateFloatAsState(if (total > 0) used.toFloat() / total else 0f, label = "storage")
    Card(shape = MaterialTheme.shapes.extraLarge, colors = tileColors()) {
        Row(Modifier.padding(horizontal = 24.dp, vertical = 20.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_storage), null, Modifier.size(32.dp))
            Column(Modifier.padding(start = 24.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Storage Used")
                    Text(Formatter.formatShortFileSize(context, used) + " / " +
                        Formatter.formatShortFileSize(context, total))
                }
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp).height(8.dp),
                )
            }
        }
    }
}

@Composable
private fun tileColors() = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)

@Composable
private fun SectionCard(title: String, subtitle: String, icon: Int, modifier: Modifier, onClick: () -> Unit) {
    Card(onClick = onClick, modifier = modifier, shape = MaterialTheme.shapes.extraLarge, colors = tileColors()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(icon), null, Modifier.size(28.dp))
            Column(Modifier.weight(1f).padding(horizontal = 24.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(subtitle, style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Icon(painterResource(R.drawable.ic_chevron), null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun HistoryScreen(app: MainActivity, pickFolder: () -> Unit, back: () -> Unit) {
    var restoring by remember { mutableStateOf<Backup?>(null) }
    var deleting by remember { mutableStateOf<Backup?>(null) }
    val context = LocalContext.current
    val history = app.backups.sortedByDescending { it.time }

    fun name(item: Backup) = Category.values().find { it.id == item.name }?.title
        ?: app.apps.find { it.pkg == item.name }?.label ?: item.name

    Page(app, "History", back, pickFolder) {
        if (history.isEmpty()) Text("No backup yet.", Modifier.padding(24.dp))
        LazyColumn {
            items(history, key = { it.uri.toString() }) { item ->
                ListItem(
                    headlineContent = { Text(name(item)) },
                    supportingContent = {
                        Text(pretty(item.time) + " · " + Formatter.formatShortFileSize(context, item.size))
                    },
                    trailingContent = {
                        Row {
                            TextButton(onClick = { deleting = item }, enabled = !app.busy) { Text("Delete") }
                            FilledTonalButton(onClick = { restoring = item }, enabled = !app.busy) {
                                Text("Restore")
                            }
                        }
                    },
                    modifier = Modifier.animateItem(),
                )
            }
        }
    }

    restoring?.let { item ->
        OptionsSheet(restoring = true, isApps = false, onDismiss = { restoring = null }) {
            restoring = null
            app.restore(listOf(item), it.passphrase)
        }
    }
    deleting?.let { item ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete backup?") },
            text = { Text("${name(item)}, ${pretty(item.time)}") },
            confirmButton = { TextButton(onClick = { deleting = null; app.delete(item) }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun CategoryScreen(app: MainActivity, category: Category, pickFolder: () -> Unit, back: () -> Unit) {
    var backingUp by remember { mutableStateOf(false) }
    var restoring by remember { mutableStateOf<Backup?>(null) }
    val history = app.backups.filter { it.name == category.id }

    Page(app, category.title, back, pickFolder, bottom = {
        BigButton(if (app.folder == null) "Choose backup folder" else "Back up now", !app.busy) {
            if (app.folder == null) pickFolder() else backingUp = true
        }
    }) {
        if (history.isEmpty()) {
            Text("No backup yet.", Modifier.padding(24.dp))
        }
        LazyColumn {
            items(history, key = { it.uri.toString() }) { item ->
                ListItem(
                    headlineContent = { Text(pretty(item.time)) },
                    trailingContent = {
                        FilledTonalButton(onClick = { restoring = item }, enabled = !app.busy) { Text("Restore") }
                    },
                    modifier = Modifier.animateItem(),
                )
            }
        }
    }

    if (backingUp) {
        OptionsSheet(restoring = false, isApps = false, onDismiss = { backingUp = false }) {
            backingUp = false
            app.backup(category, it)
        }
    }
    restoring?.let { item ->
        OptionsSheet(restoring = true, isApps = false, onDismiss = { restoring = null }) {
            restoring = null
            app.restore(listOf(item), it.passphrase)
        }
    }
}

@Composable
private fun AppsScreen(app: MainActivity, initialQuery: String, pickFolder: () -> Unit, back: () -> Unit) {
    var restoring by rememberSaveable { mutableStateOf(false) }
    var sheet by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    var query by rememberSaveable { mutableStateOf(initialQuery) }

    val installed = app.apps.filter { it.label.contains(query, true) || it.pkg.contains(query, true) }
    val saved = app.backups.filter { item ->
        Category.values().none { it.id == item.name } && item.name.contains(query, true)
    }
    val visible = if (restoring) saved.map { it.uri.toString() } else installed.map { it.pkg }

    fun toggle(key: String) {
        selected = if (key in selected) selected - key else selected + key
    }

    Page(app, "Apps", back, pickFolder, bottom = {
        val label = when {
            app.folder == null -> "Choose backup folder"
            restoring -> "Restore (${selected.size})"
            else -> "Back up (${selected.size})"
        }
        BigButton(label, !app.busy && (app.folder == null || selected.isNotEmpty())) {
            if (app.folder == null) pickFolder() else sheet = true
        }
    }) {
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            listOf("Backup", "Restore").forEachIndexed { i, label ->
                SegmentedButton(
                    selected = restoring == (i == 1),
                    onClick = { restoring = i == 1; selected = emptySet() },
                    shape = SegmentedButtonDefaults.itemShape(i, 2),
                ) { Text(label) }
            }
        }
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text("Search apps") },
            singleLine = true,
            shape = CircleShape,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
        )
        TextButton(
            onClick = { selected = if (selected.containsAll(visible)) emptySet() else visible.toSet() },
            modifier = Modifier.padding(horizontal = 8.dp),
        ) { Text("Select all / none") }
        LazyColumn(Modifier.fillMaxSize()) {
            if (restoring) {
                items(saved, key = { it.uri.toString() }) { item ->
                    val key = item.uri.toString()
                    val label = app.apps.find { it.pkg == item.name }?.label ?: item.name
                    AppRow(item.name, label, pretty(item.time), key in selected,
                        Modifier.animateItem()) { toggle(key) }
                }
            } else {
                items(installed, key = { it.pkg }) { entry ->
                    AppRow(entry.pkg, entry.label, entry.pkg, entry.pkg in selected,
                        Modifier.animateItem()) { toggle(entry.pkg) }
                }
            }
        }
    }

    if (sheet) {
        OptionsSheet(restoring = restoring, isApps = true, onDismiss = { sheet = false }) { options ->
            sheet = false
            if (restoring) {
                app.restore(app.backups.filter { it.uri.toString() in selected }, options.passphrase)
            } else {
                app.backupApps(selected.toList(), options)
            }
            selected = emptySet()
        }
    }
}

@Composable
private fun AppRow(pkg: String, title: String, subtitle: String, checked: Boolean, modifier: Modifier,
                   onClick: () -> Unit) {
    val context = LocalContext.current
    // Not installed (restore list): falls back to the generic apps icon.
    val icon = remember(pkg) {
        runCatching {
            val drawable = context.packageManager.getApplicationIcon(pkg)
            val bitmap = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888)
            drawable.setBounds(0, 0, 96, 96)
            drawable.draw(Canvas(bitmap))
            bitmap.asImageBitmap()
        }.getOrNull()
    }
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(subtitle) },
        leadingContent = {
            if (icon != null) Image(icon, null, Modifier.size(40.dp))
            else Icon(painterResource(R.drawable.ic_apps), null, Modifier.size(40.dp))
        },
        trailingContent = { Checkbox(checked = checked, onCheckedChange = null) },
        modifier = modifier.clickable(onClick = onClick),
    )
}

@Composable
private fun BigButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp).height(56.dp),
    ) { Text(label) }
}

@Composable
private fun OptionsSheet(restoring: Boolean, isApps: Boolean, onDismiss: () -> Unit, onStart: (Options) -> Unit) {
    var options by remember { mutableStateOf(Options()) }
    var confirm by remember { mutableStateOf("") }
    var keep by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }
    val pass = options.passphrase
    val showIncludes = !restoring && isApps
    val nothing = showIncludes && !(options.apk || options.data || options.protectedData || options.external)
    val valid = restoring || (!nothing && (pass.isEmpty() || (pass.length >= 8 && pass == confirm)))

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).imePadding().padding(horizontal = 24.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (showIncludes) {
                Text("What to include", style = MaterialTheme.typography.titleLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Chip("App (APK)", options.apk) { options = options.copy(apk = !options.apk) }
                    Chip("App data", options.data) { options = options.copy(data = !options.data) }
                    Chip("Protected data", options.protectedData) {
                        options = options.copy(protectedData = !options.protectedData)
                    }
                    Chip("External files", options.external) { options = options.copy(external = !options.external) }
                }
                Text("App permissions are included automatically.", style = MaterialTheme.typography.bodySmall)
                Card {
                    ListItem(
                        headlineContent = { Text("Skip cache") },
                        supportingContent = { Text("Leave temporary files behind.") },
                        trailingContent = {
                            Switch(options.skipCache, { options = options.copy(skipCache = it) })
                        },
                        colors = ListItemDefaults.colors(containerColor = CardDefaults.cardColors().containerColor),
                    )
                }
            }
            Text("Keep it private", style = MaterialTheme.typography.titleLarge)
            Secret(
                if (restoring) "Passphrase (if encrypted)" else "Passphrase (optional)", pass, visible,
                { visible = !visible },
            ) { options = options.copy(passphrase = it) }
            if (!restoring) {
                AnimatedVisibility(pass.isNotEmpty()) {
                    Secret("Confirm passphrase (min 8)", confirm, visible, { visible = !visible }) { confirm = it }
                }
                AnimatedVisibility(pass.isEmpty()) {
                    Text("Without a passphrase this backup is saved unencrypted.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                }
                Text("Backup history", style = MaterialTheme.typography.titleLarge)
                OutlinedTextField(
                    value = keep,
                    onValueChange = { keep = it.filter(Char::isDigit).take(3) },
                    label = { Text("Versions to keep") },
                    supportingText = { Text("Empty or 0 keeps every version.") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            Button(
                onClick = { onStart(options.copy(keep = keep.toIntOrNull() ?: 0)) },
                enabled = valid,
                modifier = Modifier.fillMaxWidth().height(56.dp),
            ) { Text(if (restoring) "Restore" else "Back up") }
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun Chip(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(label) },
        leadingIcon = if (selected) ({ Text("✓") }) else null,
        modifier = Modifier.animateContentSize(),
    )
}

@Composable
private fun Secret(label: String, value: String, visible: Boolean, toggle: () -> Unit, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        trailingIcon = { TextButton(onClick = toggle) { Text(if (visible) "Hide" else "Show") } },
        modifier = Modifier.fillMaxWidth(),
    )
}
