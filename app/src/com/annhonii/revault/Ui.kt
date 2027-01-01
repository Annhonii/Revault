@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.annhonii.revault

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

/** Home with one card per kind of data; each opens its own screen. */
@Composable
fun HomeScreen(app: MainActivity, pickFolder: () -> Unit) {
    var screen by rememberSaveable { mutableStateOf("") }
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
            current == APPS -> AppsScreen(app, pickFolder) { screen = "" }
            else -> Overview(app, pickFolder) { screen = it }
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
private fun Overview(app: MainActivity, pickFolder: () -> Unit, open: (String) -> Unit) {
    var backingUpAll by remember { mutableStateOf(false) }
    if (backingUpAll) {
        OptionsSheet(restoring = false, isApps = true, onDismiss = { backingUpAll = false }) {
            backingUpAll = false
            app.backupAll(it)
        }
    }
    Page(app, "ReVault", onBack = null, pickFolder = pickFolder, bottom = {
        BigButton(if (app.folder == null) "Choose backup folder" else "Backup all", !app.busy) {
            if (app.folder == null) pickFolder() else backingUpAll = true
        }
    }) {
        LazyColumn(
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            items(Category.values().toList()) { category ->
                val last = app.backups.filter { it.name == category.id }.maxByOrNull { it.time }
                SectionCard(category.title, last?.let { "Last backup: " + pretty(it.time) } ?: "No backup yet",
                    category.icon) { open(category.id) }
            }
            item {
                SectionCard("Apps", "${app.apps.size} installed", R.drawable.ic_apps) { open(APPS) }
            }
        }
    }
}

@Composable
private fun SectionCard(title: String, subtitle: String, icon: Int, onClick: () -> Unit) {
    ElevatedCard(onClick = onClick, shape = MaterialTheme.shapes.extraLarge) {
        ListItem(
            headlineContent = { Text(title) },
            supportingContent = { Text(subtitle) },
            leadingContent = {
                Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primaryContainer) {
                    Icon(painterResource(icon), null, Modifier.padding(12.dp),
                        tint = MaterialTheme.colorScheme.onPrimaryContainer)
                }
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier.padding(vertical = 8.dp),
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
private fun AppsScreen(app: MainActivity, pickFolder: () -> Unit, back: () -> Unit) {
    var restoring by rememberSaveable { mutableStateOf(false) }
    var sheet by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    var query by rememberSaveable { mutableStateOf("") }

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
