package cz.core2flash.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.Switch
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cz.core2flash.flash.Outcome
import cz.core2flash.flash.Stage
import cz.core2flash.flash.StageState
import cz.core2flash.pkg.FwVersion
import cz.core2flash.pkg.PackageBuilder.AppForm

class ScreenActions(
    val selectDevice: (String) -> Unit,
    val refreshDevices: () -> Unit,
    val selectFirmware: (FwVersion) -> Unit,
    val downloadFirmware: () -> Unit,
    val refreshCatalog: () -> Unit,
    val pickApp: () -> Unit,
    val setOriginal: (Boolean) -> Unit,
    val pickCustom: () -> Unit,
    val clearCustom: () -> Unit,
    val setAppForm: (AppForm) -> Unit,
    val setPad: (Boolean) -> Unit,
    val setOffered: (String) -> Unit,
    val preflight: () -> Unit,
    val saveZip: () -> Unit,
    val flash: () -> Unit,
    val cancel: () -> Unit,
    val copyLog: () -> Unit,
    val openSuuntoApp: () -> Unit,
    /** System "App info" page of a package (permissions, force stop). */
    val openAppInfo: (String) -> Unit,
)

/** Header band; the status bar icons are drawn light on top of it. */
val HeaderColor = Color(0xFF0E3440)
private val Ok = Color(0xFF1E6B3A)
private val Bad = Color(0xFFB3261E)
private val Warn = Color(0xFF8A5A00)
private val Muted = Color(0xFF5F6B70)

@Composable
fun FlashScreen(s: UiState, a: ScreenActions) {
    var confirm by remember { mutableStateOf(false) }
    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        // Fixed band behind the status bar: it stays in the header colour while the content scrolls.
        Spacer(
            Modifier
                .fillMaxWidth()
                .background(HeaderColor)
                .windowInsetsTopHeight(WindowInsets.statusBars),
        )
        Column(
            Modifier
                .weight(1f)
                .verticalScroll(rememberScrollState()),
        ) {
        Header()
        Column(
            Modifier
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            WatchSection(s, a)
            FirmwareSection(s, a)
            val mod = !s.original && s.custom == null
            if (mod) ModSection(s, a)
            val next = if (mod) 4 else 3
            PreflightSection(next, s, a)
            FlashSection(next + 1, s, a) { confirm = true }
            Spacer(Modifier.height(24.dp))
        }
        }
    }

    if (confirm) ConfirmFlashDialog(s, onDismiss = { confirm = false }, onFlash = { confirm = false; a.flash() })
}

@Composable
private fun ConfirmFlashDialog(s: UiState, onDismiss: () -> Unit, onFlash: () -> Unit) {
    val watch = s.devices.firstOrNull { it.address == s.selectedMac }?.let { "Suunto Core 2 (${it.serial})" } ?: "—"
    val what =
        when {
            s.custom != null -> "Custom ZIP ${s.custom.name}"
            s.original -> "Official firmware ${s.selectedFw ?: ""}"
            else -> s.app?.name ?: "Modified Application"
        }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Text("⚡", fontSize = 28.sp) },
        title = { Text("Ready to flash", fontWeight = FontWeight.SemiBold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.medium)
                        .background(HeaderColor)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    SummaryLine("Watch", watch)
                    SummaryLine("Firmware", what)
                    SummaryLine("Offered as", s.verifiedOffered ?: s.offered)
                    SummaryLine("Base", s.selectedFw?.toString() ?: "—")
                }
                Text("Before you start", style = MaterialTheme.typography.labelLarge)
                CheckLine("🔋", "Watch charged (at least 25 %) and awake, phone right next to it.")
                CheckLine("📵", "The Suunto app has no Nearby devices permission. Force stop alone is not enough; toggle Bluetooth after changing it.")
                CheckLine("⌚", "Confirm the update on the watch when it asks.")
                CheckLine("📱", "Keep this app open until the result is shown (S7).")
                Text(
                    "The package passed Build and Verify and is sent byte for byte. If the watch has downloaded a different image before, " +
                        "offer a version it has not seen yet (Expert mode).",
                    style = MaterialTheme.typography.bodySmall,
                    color = Muted,
                )
            }
        },
        confirmButton = {
            Button(onClick = onFlash, colors = ButtonDefaults.buttonColors(containerColor = Bad)) { Text("Flash") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Back") } },
    )
}

@Composable
private fun SummaryLine(label: String, value: String) {
    Row {
        Text(label, style = MaterialTheme.typography.bodySmall, color = Color(0xFFA9C2CA), modifier = Modifier.width(84.dp))
        Text(value, style = MaterialTheme.typography.bodyMedium, color = Color.White, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun CheckLine(icon: String, text: String) {
    Row(verticalAlignment = Alignment.Top) {
        Text(icon, modifier = Modifier.width(28.dp))
        Text(text, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun Header() {
    Box(
        Modifier
            .fillMaxWidth()
            .background(HeaderColor)
            .padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Suunto Core 2 Flasher II", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold, color = Color.White)
            Text(
                "OTA tool for flashing firmware to the Suunto Core 2 (Explorer A). Do not use it with any other watch.",
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFFD5E3E8),
            )
        }
    }
}

@Composable
private fun WatchSection(s: UiState, a: ScreenActions) {
    Section(1, "Watch") {
        if (!s.btPermission) Text("Bluetooth permission is missing.", color = Bad)
        if (s.devices.isEmpty()) {
            Text("No paired Suunto Core 2 found. Pair the watch in the system Bluetooth settings.", style = MaterialTheme.typography.bodySmall)
        }
        s.devices.forEach { d ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = d.address == s.selectedMac, onClick = { a.selectDevice(d.address) }, enabled = !s.flashing)
                Text("Suunto Core 2 (${d.serial})", style = MaterialTheme.typography.bodyMedium)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = a.refreshDevices, enabled = !s.flashing) { Text("Refresh") }
            OutlinedButton(onClick = a.openSuuntoApp) { Text("Suunto app settings") }
        }
        if (s.linkBlockers.isEmpty()) {
            Text("No known app has Bluetooth access, so only this flasher will talk to the watch.", style = MaterialTheme.typography.bodySmall, color = Ok)
        } else {
            Text(
                "Flashing is blocked: these apps have the Nearby devices permission and would connect to the watch over the same " +
                    "Bluetooth link, dropping the flasher's connection and answering the watch's firmware reads themselves.",
                style = MaterialTheme.typography.bodySmall,
                color = Bad,
            )
            s.linkBlockers.forEach { b ->
                Text("${b.client.label}: ${b.client.howToStop}", style = MaterialTheme.typography.bodySmall, color = Bad)
                OutlinedButton(onClick = { a.openAppInfo(b.client.packageName) }) { Text("Open ${b.client.label} settings") }
            }
            Text(
                "Keep the Suunto app installed: the flasher loads its libmds library. Turn Bluetooth off and on after changing the permission.",
                style = MaterialTheme.typography.bodySmall,
                color = Warn,
            )
        }
        Collapsible("Details", "MDS engine, Suunto app ${s.suuntoApp ?: "not installed"}, app permissions", startOpen = s.suuntoApp == null) {
            Mono("MDS engine: ${s.engine}\nSuunto app: ${s.suuntoApp ?: "NOT INSTALLED (needed for the OTA channel)"}")
            if (s.linkGuardText.isNotBlank()) Mono(s.linkGuardText)
        }
    }
}

@Composable
private fun FirmwareSection(s: UiState, a: ScreenActions) {
    Section(2, "Choose firmware") {
        Text(
            if (s.original) {
                "Pick the official version to install on the watch."
            } else if (s.custom != null) {
                "Pick the official version your watch runs now. The custom ZIP is checked against it."
            } else {
                "Pick the official version your watch runs now. The modified Application must be built from this version."
            },
            style = MaterialTheme.typography.bodySmall,
        )
        FirmwareDropdown(s, a)
        Text(s.catalogStatus, style = MaterialTheme.typography.bodySmall, color = Muted)
        val row = s.selectedRow
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = a.downloadFirmware, enabled = row != null && !row.downloaded && !s.flashing && s.busy == null) {
                Text(if (row?.downloaded == true) "Downloaded" else "Download ${row?.fw?.version ?: ""}")
            }
            OutlinedButton(onClick = a.refreshCatalog, enabled = s.busy == null) { Text("Reload list") }
        }
        if (row != null && row.downloaded) {
            Text(
                if (s.base != null) "Official ${row.fw.version} is already downloaded and is used as the base." else "Official ${row.fw.version} is already downloaded.",
                style = MaterialTheme.typography.bodySmall,
                color = Ok,
            )
        }
        s.base?.let { b -> Collapsible("Package details", b.name) { Mono("${b.name}\n${s.baseInfo ?: ""}") } }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Flash original firmware", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                Text(
                    "Sends Suunto's official firmware instead of a modified Application, offered as a higher version so the " +
                        "watch accepts it (e.g. to go back to stock). The official image only gets 4 bytes of 0xFF padding and a new " +
                        "CRC, because the watch ignores an Application with the same length as the installed one.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Muted,
                )
            }
            Spacer(Modifier.width(8.dp))
            Switch(checked = s.original, onCheckedChange = a.setOriginal, enabled = !s.flashing)
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Custom ZIP", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                Text(
                    "Flash your own complete OTA package instead. It is sent unchanged and must pass the pre-flight against the " +
                        "official version above: Bootloaders and Bluetooth identical, Application sealed, version higher.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Muted,
                )
            }
            Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = a.pickCustom, enabled = !s.flashing) { Text(if (s.custom == null) "Choose ZIP" else "Change") }
        }
        s.custom?.let { c ->
            Mono("${c.name}  ${c.bytes.size} B\nSHA-256 ${c.sha}")
            TextButton(onClick = a.clearCustom, enabled = !s.flashing) { Text("Remove custom ZIP") }
        }
        if (s.original) {
            Expert(summary = "offered ${s.offered.ifBlank { "—" }}") {
                Text(
                    "The official firmware is sent as this version. By default it is one patch above the official version, " +
                        "which the watch accepts as an update.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Muted,
                )
                OfferedField(s, a)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FirmwareDropdown(s: UiState, a: ScreenActions) {
    var open by remember { mutableStateOf(false) }
    val enabled = !s.flashing && s.firmwares.isNotEmpty()
    ExposedDropdownMenuBox(expanded = open, onExpandedChange = { if (enabled) open = it }) {
        OutlinedTextField(
            value = s.selectedRow?.fw?.version?.toString() ?: "No official firmware listed",
            onValueChange = {},
            readOnly = true,
            enabled = enabled,
            singleLine = true,
            label = { Text("Official version") },
            supportingText = s.selectedRow?.let { row -> { RowDetails(row) } },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = open) },
            modifier = Modifier
                .fillMaxWidth()
                .menuAnchor(MenuAnchorType.PrimaryNotEditable, enabled),
        )
        ExposedDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            s.firmwares.forEach { row ->
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(row.fw.version.toString(), fontWeight = if (row.fw.version == s.selectedFw) FontWeight.Bold else FontWeight.Normal)
                            RowDetails(row)
                        }
                    },
                    onClick = {
                        open = false
                        a.selectFirmware(row.fw.version)
                    },
                    contentPadding = ExposedDropdownMenuDefaults.ItemContentPadding,
                )
            }
        }
    }
}

@Composable
private fun RowDetails(row: FirmwareRow) {
    Text(
        buildAnnotatedString {
            append(row.fw.uploadDate?.let { "released $it" } ?: "official")
            if (row.downloaded) {
                append("  ·  ")
                withStyle(SpanStyle(color = Ok, fontWeight = FontWeight.Medium)) { append("downloaded") }
            }
        },
        style = MaterialTheme.typography.bodySmall,
    )
}

/** Collapsed by default: advanced inputs that normally keep their defaults. */
@Composable
private fun Expert(summary: String, content: @Composable () -> Unit) = Collapsible("Expert mode", summary, content = content)

/** Header row that expands [content]; [summary] is shown only while collapsed. */
@Composable
private fun Collapsible(title: String, summary: String?, startOpen: Boolean = false, content: @Composable () -> Unit) {
    var expert by rememberSaveable(startOpen) { mutableStateOf(startOpen) }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .clickable { expert = !expert }
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.labelLarge)
            if (!expert && summary != null) Text(summary, style = MaterialTheme.typography.bodySmall, color = Muted)
        }
        Text(if (expert) "▲" else "▼", color = Muted)
    }
    AnimatedVisibility(expert) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
    }
}

@Composable
private fun OfferedField(s: UiState, a: ScreenActions) {
    OutlinedTextField(
        value = s.offered,
        onValueChange = a.setOffered,
        label = { Text("Offered version (X.Y.Z, higher than the base)") },
        singleLine = true,
        enabled = !s.flashing,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun ModSection(s: UiState, a: ScreenActions) {
    Section(3, "Modified Application") {
        OutlinedButton(onClick = a.pickApp, enabled = !s.flashing) { Text("Choose .bin…") }
        s.app?.let { Mono("${it.name}  ${it.bytes.size} B\nSHA-256 ${it.sha}") }

        Expert(summary = (if (s.appForm == AppForm.SEALED) "Sealed image" else "Body without trailer") + " · offered ${s.offered.ifBlank { "—" }}") {
            Label("What the .bin contains")
            FormOption(
                selected = s.appForm == AppForm.SEALED,
                enabled = !s.flashing,
                title = "Sealed image (used unchanged)",
                hint = "Pick this when the .bin is a complete Application image that already ends with its 4-byte CRC32 trailer, " +
                    "e.g. a file from an official package or a mod tool that seals its output. The pre-flight checks the trailer.",
            ) { a.setAppForm(AppForm.SEALED) }
            FormOption(
                selected = s.appForm == AppForm.BODY,
                enabled = !s.flashing,
                title = "Body without trailer (the tool seals it)",
                hint = "Pick this when the .bin is your edited image without the last 4 bytes (no CRC32 trailer yet). The flasher " +
                    "writes the image length into the header and appends the trailer (§3.3), once. If unsure, try Sealed first: " +
                    "the pre-flight fails when the trailer is not valid.",
            ) { a.setAppForm(AppForm.BODY) }
            if (s.appForm == AppForm.BODY) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(s.padIfSame, a.setPad, enabled = !s.flashing)
                    Text("If the length equals the base, pad the body with 4 bytes of 0xFF", style = MaterialTheme.typography.bodySmall)
                }
            }
            OfferedField(s, a)
        }
    }
}

@Composable
private fun PreflightSection(n: Int, s: UiState, a: ScreenActions) {
    Section(n, "Build and Verify (S0)") {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Button(onClick = a.preflight, enabled = !s.flashing && s.busy == null && s.base != null && (s.original || s.custom != null || s.app != null)) {
                Text(if (s.custom != null) "Verify" else "Build and verify")
            }
            if (s.builtZip != null) OutlinedButton(onClick = a.saveZip) { Text("Save ZIP") }
        }
        s.busy?.let {
            Text(it, style = MaterialTheme.typography.bodySmall)
            LinearProgressIndicator(Modifier.fillMaxWidth())
        }
        s.preflightText?.let {
            Text(if (s.preflightOk) "PRE-FLIGHT OK" else "PRE-FLIGHT FAILED", color = if (s.preflightOk) Ok else Bad, fontWeight = FontWeight.Bold)
            Collapsible("Details", if (s.preflightOk) "What the package contains and what was checked" else null, startOpen = !s.preflightOk) {
                Mono(it, scroll = true)
            }
        }
    }
}

@Composable
private fun FlashSection(n: Int, s: UiState, a: ScreenActions, onFlash: () -> Unit) {
    Section(n, "Flash (S1–S7)") {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = onFlash,
                enabled = s.preflightOk && !s.flashing && s.selectedMac != null && s.linkBlockers.isEmpty(),
                colors = ButtonDefaults.buttonColors(containerColor = Bad),
                modifier = Modifier.weight(1f),
            ) { Text("Flash") }
            OutlinedButton(onClick = a.cancel, enabled = s.flashing, modifier = Modifier.weight(1f)) { Text("Cancel") }
        }
        if (s.commLogPath != null && (s.outcome == Outcome.FAILED || s.outcome == Outcome.NOT_CONFIRMED)) {
            OutlinedButton(
                onClick = a.copyLog,
                modifier = Modifier.fillMaxWidth(),
                border = BorderStroke(1.dp, Bad),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = Bad),
            ) { Text("Copy comm log") }
        }
        if (!s.preflightOk) Text("Flashing is available after a successful pre-flight of the current inputs.", style = MaterialTheme.typography.bodySmall)
        if (s.linkBlockers.isNotEmpty()) {
            Text(
                "Flashing is blocked while ${s.linkBlockers.joinToString { it.client.label }} has the Nearby devices permission (section 1).",
                style = MaterialTheme.typography.bodySmall,
                color = Bad,
            )
        }
        Stage.entries.forEach { st -> StageRow(st, s.stages[st] ?: StageView()) }
        s.parts.forEach { (label, pct) -> Progress("Watch reads $label", pct) }
        s.watchProgress?.let { Progress("Progress reported by the watch", it) }
        s.dfu?.let { Text("Radio DFU: $it", style = MaterialTheme.typography.bodySmall) }
        s.outcome?.let { o ->
            val c = when (o) { Outcome.CONFIRMED -> Ok; Outcome.NOT_CONFIRMED -> Warn; else -> Bad }
            Text(o.title, color = c, fontWeight = FontWeight.Bold)
            s.outcomeMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        }
        if (s.log.isNotEmpty()) Mono(s.log.takeLast(40).joinToString("\n"), scroll = true)
    }
}

@Composable
private fun FormOption(selected: Boolean, enabled: Boolean, title: String, hint: String, onClick: () -> Unit) {
    Row(verticalAlignment = Alignment.Top) {
        RadioButton(selected, onClick, enabled = enabled)
        Column(Modifier.padding(top = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(hint, style = MaterialTheme.typography.bodySmall, color = Muted)
        }
    }
}

@Composable
private fun Section(number: Int, title: String, content: @Composable () -> Unit) {
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                buildAnnotatedString {
                    withStyle(SpanStyle(color = HeaderColor, fontWeight = FontWeight.Bold)) { append("$number.") }
                    append(" ")
                    append(title)
                },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            content()
        }
    }
}

@Composable
private fun Label(t: String) = Text(t, style = MaterialTheme.typography.labelLarge)

@Composable
private fun Mono(t: String, scroll: Boolean = false) {
    val m = Modifier
        .fillMaxWidth()
        .clip(MaterialTheme.shapes.small)
        .background(Color(0x0F000000))
        .padding(8.dp)
    Text(
        t,
        fontFamily = FontFamily.Monospace,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        modifier = if (scroll) m.horizontalScroll(rememberScrollState()) else m,
        softWrap = !scroll,
    )
}

@Composable
private fun Progress(label: String, pct: Int) {
    Column {
        Text("$label  $pct %", style = MaterialTheme.typography.bodySmall)
        LinearProgressIndicator(progress = { pct / 100f }, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun StageRow(stage: Stage, v: StageView) {
    val color =
        when (v.state) {
            StageState.PENDING -> Color(0xFFBDBDBD)
            StageState.RUNNING -> Color(0xFF1A4A8C)
            StageState.DONE -> Ok
            StageState.FAILED -> Bad
            StageState.SKIPPED -> Color(0xFF9E9E9E)
        }
    Row(verticalAlignment = Alignment.Top) {
        Spacer(
            Modifier
                .padding(top = 5.dp)
                .size(10.dp)
                .clip(CircleShape)
                .background(color),
        )
        Spacer(Modifier.width(8.dp))
        Column {
            Text("${stage.code}  ${stage.title}", style = MaterialTheme.typography.bodyMedium, fontWeight = if (v.state == StageState.RUNNING) FontWeight.Bold else FontWeight.Normal)
            v.detail?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = if (v.state == StageState.FAILED) Bad else Color.Unspecified) }
        }
    }
}
