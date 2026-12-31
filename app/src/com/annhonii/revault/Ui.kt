@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package com.annhonii.revault

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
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

private const val PHONE = "phone"

private fun pretty(time: String): String = runCatching {
    SimpleDateFormat("d MMM yyyy, HH:mm", Locale.getDefault())
        .format(SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).parse(time)!!)
}.getOrDefault(time)

@Composable
fun HomeScreen(app: MainActivity, pickFolder: () -> Unit) {
    var restoring by rememberSaveable { mutableStateOf(false) }
    var sheet by rememberSaveable { mutableStateOf(false) }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    val scroll = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    fun toggle(key: String) {
        selected = if (key in selected) selected - key else selected + key
    }

    Scaffold(
        modifier = Modifier.nestedScroll(scroll.nestedScrollConnection),
        topBar = {
            LargeTopAppBar(
                title = { Text("ReVault") },
                actions = { TextButton(onClick = pickFolder) { Text("Folder") } },
                scrollBehavior = scroll,
            )
        },
        bottomBar = {
            Button(
                onClick = { if (app.folder == null) pickFolder() else sheet = true },
                enabled = !app.busy && (app.folder == null || selected.isNotEmpty()),
                modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp).height(56.dp),
            ) {
                Text(when {
                    app.folder == null -> "Choose backup folder"
                    restoring -> "Restore (${selected.size})"
                    else -> "Back up (${selected.size})"
                })
            }
        },
    ) { padding ->
        Column(Modifier.padding(padding).fillMaxSize()) {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                listOf("Backup", "Restore").forEachIndexed { i, label ->
                    SegmentedButton(
                        selected = restoring == (i == 1),
                        onClick = { restoring = i == 1; selected = emptySet() },
                        shape = SegmentedButtonDefaults.itemShape(i, 2),
                    ) { Text(label) }
                }
            }
            AnimatedVisibility(app.busy || app.log.isNotEmpty()) {
                Card(Modifier.fillMaxWidth().padding(16.dp).animateContentSize()) {
                    Column(Modifier.padding(16.dp)) {
                        if (app.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                        app.log.takeLast(4).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
                    }
                }
            }
            AnimatedContent(restoring, label = "tab") { restore ->
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 8.dp)) {
                    if (restore) {
                        items(app.backups, key = { it.uri.toString() }) { item ->
                            val key = item.uri.toString()
                            Row2(if (item.name == PHONE) "Phone data" else item.name, pretty(item.time),
                                key in selected, Modifier.animateItem()) { toggle(key) }
                        }
                    } else {
                        item(key = PHONE) {
                            Row2("Phone data", "Wi-Fi, SMS, call log, contacts", PHONE in selected,
                                Modifier.animateItem()) { toggle(PHONE) }
                            HorizontalDivider()
                        }
                        items(app.apps, key = { it.pkg }) { entry ->
                            Row2(entry.label, entry.pkg, entry.pkg in selected, Modifier.animateItem()) {
                                toggle(entry.pkg)
                            }
                        }
                    }
                }
            }
        }
    }

    if (sheet) {
        OptionsSheet(
            restoring = restoring,
            hasApps = selected.any { it != PHONE },
            onDismiss = { sheet = false },
        ) { options ->
            sheet = false
            if (restoring) {
                app.restore(app.backups.filter { it.uri.toString() in selected }, options.passphrase)
            } else {
                app.backup(PHONE in selected, selected.filter { it != PHONE }, options)
            }
            selected = emptySet()
        }
    }
}

@Composable
private fun Row2(title: String, subtitle: String, checked: Boolean, modifier: Modifier, onClick: () -> Unit) {
    ListItem(
        headlineContent = { Text(title) },
        supportingContent = { Text(subtitle) },
        trailingContent = { Checkbox(checked = checked, onCheckedChange = null) },
        modifier = modifier.clickable(onClick = onClick),
    )
}

@Composable
private fun OptionsSheet(restoring: Boolean, hasApps: Boolean, onDismiss: () -> Unit, onStart: (Options) -> Unit) {
    var options by remember { mutableStateOf(Options()) }
    var confirm by remember { mutableStateOf("") }
    var keep by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }
    val pass = options.passphrase
    val showIncludes = !restoring && hasApps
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
                    Text("Without a passphrase, Wi-Fi passwords and app data are saved unencrypted.",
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
