package cz.core2otalite.ui

import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.Hyphens
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import cz.core2otalite.flash.Outcome
import cz.core2otalite.flash.Stage
import cz.core2otalite.flash.StageState

class ScreenActions(
    val selectDevice: (String) -> Unit,
    val refreshDevices: () -> Unit,
    val setChoice: (Choice) -> Unit,
    val selectMod: (String) -> Unit,
    val retry: () -> Unit,
    val flash: () -> Unit,
    val cancel: () -> Unit,
    val dismissResult: () -> Unit,
    val openAppInfo: (String) -> Unit,
)

val HeaderColor = Color(0xFF0E3440)
private val Ok = Color(0xFF1E6B3A)
private val Bad = Color(0xFFB3261E)
private val Muted = Color(0xFF5F6B70)

@Composable
fun LiteScreen(s: UiState, a: ScreenActions) {
    var confirm by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Spacer(Modifier.fillMaxWidth().background(HeaderColor).windowInsetsTopHeight(WindowInsets.statusBars))
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
            Header()
            Column(
                Modifier.windowInsetsPadding(WindowInsets.navigationBars).padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                WatchCard(s, a)
                FirmwareCard(s, a)
                FlashCard(s, a) { confirm = true }
                Spacer(Modifier.height(16.dp))
            }
        }
    }
    if (confirm) ConfirmDialog(s, onDismiss = { confirm = false }, onFlash = { confirm = false; a.flash() })
}

@Composable
private fun Header() {
    Column(
        Modifier.fillMaxWidth().background(HeaderColor).padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text("Core2OTA Lite", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold, color = Color.White)
        Text("Firmware updates for the Suunto Core 2", style = MaterialTheme.typography.bodySmall, color = Color(0xFFD5E3E8))
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            content()
        }
    }
}

@Composable
private fun Body(t: String, color: Color = Color.Unspecified) =
    Text(t, style = MaterialTheme.typography.bodyMedium.copy(lineBreak = LineBreak.Paragraph), color = color)

@Composable
private fun Small(t: String, color: Color = Muted) =
    Text(t, style = MaterialTheme.typography.bodySmall.copy(lineBreak = LineBreak.Paragraph), color = color)

// --- watch -------------------------------------------------------------------------------

@Composable
private fun WatchCard(s: UiState, a: ScreenActions) {
    SectionCard("Watch") {
        when {
            !s.btPermission -> Body("Allow Bluetooth access (Nearby devices) for this app to find the watch.", Bad)
            s.devices.isEmpty() -> {
                Body("No Suunto Core 2 found. Pair the watch with the phone (Suunto app or Bluetooth settings), then tap Refresh.")
                OutlinedButton(onClick = a.refreshDevices) { Text("Refresh") }
            }
            s.devices.size == 1 -> Body("⌚  Suunto Core 2 (${s.devices[0].serial})")
            else ->
                s.devices.forEach { d ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = d.address == s.selectedMac, onClick = { a.selectDevice(d.address) }, enabled = !s.flashing)
                        Body("Suunto Core 2 (${d.serial})")
                    }
                }
        }
        if (!s.suuntoInstalled) {
            Body("The Suunto app must be installed: this app uses its Bluetooth library to talk to the watch.", Bad)
        }
        s.blockers.forEach { b ->
            Column(
                Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).background(Color(0x14B3261E)).padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Body("Turn off Bluetooth access for the ${b.client.label} app", Bad)
                Small(
                    if (b.client.packageName == "com.stt.android.suunto") {
                        "It would connect to the watch during the update and break it. Open its settings → Permissions → Nearby devices → Don't allow. " +
                            "Turn it back on after the update."
                    } else {
                        b.client.howToStop
                    },
                    Color(0xFF5A1A16),
                )
                OutlinedButton(onClick = { a.openAppInfo(b.client.packageName) }) { Text("Open ${b.client.label} settings") }
            }
        }
    }
}

// --- firmware ----------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FirmwareCard(s: UiState, a: ScreenActions) {
    SectionCard("Firmware") {
        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
            SegmentedButton(
                selected = s.choice == Choice.MOD,
                onClick = { a.setChoice(Choice.MOD) },
                shape = SegmentedButtonDefaults.itemShape(0, 2),
                enabled = !s.flashing,
            ) { Text("Modified", maxLines = 1) }
            SegmentedButton(
                selected = s.choice == Choice.ORIGINAL,
                onClick = { a.setChoice(Choice.ORIGINAL) },
                shape = SegmentedButtonDefaults.itemShape(1, 2),
                enabled = !s.flashing,
            ) { Text("Original Suunto", maxLines = 1) }
        }
        when (s.choice) {
            Choice.MOD -> ModPart(s, a)
            Choice.ORIGINAL -> {
                val v = s.latest?.version
                Body(
                    if (v != null) {
                        "Installs Suunto's official firmware $v, the latest version. Use it to go back to the original firmware."
                    } else {
                        "Installs Suunto's latest official firmware."
                    },
                )
            }
        }
        Status(s, a)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModPart(s: UiState, a: ScreenActions) {
    if (s.mods.isEmpty()) {
        if (s.modsLoading) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(10.dp))
                Body("Loading the firmware list…")
            }
        } else {
            Body(s.modsError ?: "No modified firmware available.", Bad)
            OutlinedButton(onClick = a.retry) { Text("Try again") }
        }
        return
    }
    var open by remember { mutableStateOf(false) }
    val enabled = !s.flashing
    ExposedDropdownMenuBox(expanded = open && enabled, onExpandedChange = { if (enabled) open = it }) {
        OutlinedTextField(
            value = s.selectedMod?.title ?: "Choose firmware",
            onValueChange = {},
            readOnly = true,
            singleLine = true,
            enabled = enabled,
            label = { Text("Modified firmware") },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = open) },
            modifier = Modifier.fillMaxWidth().menuAnchor(MenuAnchorType.PrimaryNotEditable, enabled),
        )
        ExposedDropdownMenu(expanded = open && enabled, onDismissRequest = { open = false }) {
            s.mods.forEachIndexed { i, m ->
                DropdownMenuItem(
                    text = {
                        Text(m.title + if (i == 0) "  · newest" else "", maxLines = 2, overflow = TextOverflow.Ellipsis)
                    },
                    onClick = {
                        open = false
                        a.selectMod(m.folderId)
                    },
                    contentPadding = ExposedDropdownMenuDefaults.ItemContentPadding,
                )
            }
        }
    }
    s.modsError?.let { Small(it) }
    s.selectedMod?.notes?.let { NotesView(it) }
}

@Composable
private fun Status(s: UiState, a: ScreenActions) {
    when {
        s.preparing != null ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(10.dp))
                Small(s.preparing, Color.Unspecified)
            }
        s.problem != null ->
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Body("✗  ${s.problem}", Bad)
                OutlinedButton(onClick = a.retry, enabled = !s.flashing) { Text("Try again") }
            }
        s.ready != null -> Body("✓  Checked and ready · built on Suunto ${s.ready.builtOn}", Ok)
    }
}

/**
 * Release notes as plain wrapped text. Hard line breaks of the file are kept only between
 * paragraphs; runs of spaces are collapsed; bullet lines (·, •, -, *, –) get a hanging indent so
 * wrapped lines stay aligned with the text, not the bullet; a short line followed by bullets is a heading.
 */
@Composable
private fun NotesView(raw: String) {
    val lines = raw.replace(' ', ' ').lines().map { it.replace(Regex("[ \\t]+"), " ").trim() }
    val start = lines.indexOfFirst { it.isNotEmpty() }.let { if (it >= 0 && lines[it].contains("release notes", true)) it + 1 else 0 }
    val bullet = Regex("""^[·•\-*–]\s*(.+)$""")
    Column(
        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).background(Color(0x0A0E3440)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text("What's in this release", style = MaterialTheme.typography.labelLarge, color = HeaderColor)
        var gap = false
        for (i in start until lines.size) {
            val l = lines[i]
            if (l.isEmpty()) {
                gap = true
                continue
            }
            if (gap) Spacer(Modifier.height(4.dp))
            gap = false
            val b = bullet.find(l)
            val next = lines.drop(i + 1).firstOrNull { it.isNotEmpty() }
            when {
                b != null ->
                    Row(Modifier.fillMaxWidth()) {
                        Text("•", style = MaterialTheme.typography.bodySmall, color = HeaderColor, modifier = Modifier.width(14.dp))
                        Text(
                            b.groupValues[1],
                            style = MaterialTheme.typography.bodySmall.copy(lineBreak = LineBreak.Paragraph, hyphens = Hyphens.Auto),
                            modifier = Modifier.weight(1f),
                        )
                    }
                l.startsWith("@") -> Small(l.removePrefix("@").trim())
                l.length <= 40 && !l.endsWith('.') && next != null && bullet.containsMatchIn(next) ->
                    Text(l, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 6.dp))
                else ->
                    Text(l, style = MaterialTheme.typography.bodySmall.copy(lineBreak = LineBreak.Paragraph, hyphens = Hyphens.Auto))
            }
        }
    }
}

// --- flash -------------------------------------------------------------------------------

private class Step(val title: String, val stages: List<Stage>)

private val STEPS =
    listOf(
        Step("Connecting to the watch", listOf(Stage.S0, Stage.S1)),
        Step("Checking the watch", listOf(Stage.S2)),
        Step("Sending firmware", listOf(Stage.S3, Stage.S4)),
        Step("Installing (the watch restarts)", listOf(Stage.S5, Stage.S6)),
        Step("Confirming the new version", listOf(Stage.S7)),
    )

@Composable
private fun FlashCard(s: UiState, a: ScreenActions, onFlash: () -> Unit) {
    SectionCard("Update") {
        val running = s.flashing || s.outcome != null
        if (!running) {
            Button(
                onClick = onFlash,
                enabled = s.canFlash,
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) { Text("Flash", fontSize = 17.sp) }
            Small("Keep the phone next to the watch and this app open until the result is shown.")
            return@SectionCard
        }
        STEPS.forEach { step ->
            val states = step.stages.mapNotNull { s.stages[it] }
            val state =
                when {
                    states.any { it == StageState.FAILED } -> StageState.FAILED
                    states.isNotEmpty() && step.stages.all { s.stages[it] == StageState.DONE } -> StageState.DONE
                    states.isNotEmpty() -> StageState.RUNNING
                    else -> StageState.PENDING
                }
            StepRow(step.title, state)
            if (step.stages.contains(Stage.S4) && state == StageState.RUNNING) {
                val p = s.percent
                Column(Modifier.padding(start = 22.dp)) {
                    if (p == null) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(progress = { p / 100f }, modifier = Modifier.fillMaxWidth())
                        Small("$p %", Color.Unspecified)
                    }
                }
            }
        }
        if (s.flashing) {
            OutlinedButton(onClick = a.cancel, modifier = Modifier.fillMaxWidth()) { Text("Cancel") }
        }
        s.outcome?.let { Result(it, s, a) }
    }
}

@Composable
private fun StepRow(title: String, state: StageState) {
    val color =
        when (state) {
            StageState.DONE -> Ok
            StageState.FAILED -> Bad
            StageState.RUNNING -> Color(0xFF1A4A8C)
            else -> Color(0xFFBDBDBD)
        }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(12.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(10.dp))
        Text(
            title,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = if (state == StageState.RUNNING) FontWeight.SemiBold else FontWeight.Normal,
            color = if (state == StageState.PENDING) Muted else Color.Unspecified,
        )
    }
}

@Composable
private fun Result(o: Outcome, s: UiState, a: ScreenActions) {
    val (bg, title, text) =
        when (o) {
            Outcome.CONFIRMED ->
                Triple(Color(0x1A1E6B3A), "✓  Update complete", "Your watch now runs ${s.ready?.title ?: "the new firmware"}.")
            Outcome.NOT_CONFIRMED ->
                Triple(
                    Color(0x1A8A5A00),
                    "Firmware sent",
                    "The watch received the whole firmware, but did not confirm the new version. Check the watch (Settings → About) before you flash again.",
                )
            Outcome.ABORTED -> Triple(Color(0x14000000), "Cancelled", "Nothing more is sent. You can start again.")
            Outcome.FAILED -> Triple(Color(0x14B3261E), "✗  Update failed", s.outcomeMessage ?: "")
        }
    Column(
        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small).background(bg).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        Body(text)
        if (!s.flashing) TextButton(onClick = a.dismissResult) { Text("OK") }
    }
}

@Composable
private fun ConfirmDialog(s: UiState, onDismiss: () -> Unit, onFlash: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Text("⌚", fontSize = 28.sp) },
        title = { Text("Update the watch?", fontWeight = FontWeight.SemiBold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(
                    Modifier.fillMaxWidth().clip(MaterialTheme.shapes.medium).background(HeaderColor).padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(s.ready?.title ?: "", color = Color.White, fontWeight = FontWeight.SemiBold)
                    Text("Suunto Core 2 (${s.watch?.serial ?: "—"})", color = Color(0xFFD5E3E8), style = MaterialTheme.typography.bodySmall)
                }
                Check("🔋", "The watch is charged (at least 25 %).")
                Check("📱", "The phone stays next to the watch and this app stays open.")
                Check("⌚", "If the watch asks, confirm the update on the watch.")
                Small("You flash at your own risk.")
            }
        },
        confirmButton = { Button(onClick = onFlash, colors = ButtonDefaults.buttonColors(containerColor = HeaderColor)) { Text("Flash") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Back") } },
    )
}

@Composable
private fun Check(icon: String, text: String) {
    Row(verticalAlignment = Alignment.Top) {
        Text(icon, modifier = Modifier.width(28.dp))
        Text(text, style = MaterialTheme.typography.bodySmall.copy(lineBreak = LineBreak.Paragraph), modifier = Modifier.weight(1f))
    }
}
