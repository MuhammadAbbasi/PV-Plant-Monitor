package com.example.pvmonitor.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.pvmonitor.data.Api
import com.example.pvmonitor.data.ApiResult
import com.example.pvmonitor.data.EquipmentInfo
import com.example.pvmonitor.data.SafetyTopic
import com.example.pvmonitor.data.WorkSetup
import com.example.pvmonitor.logic.clock
import com.example.pvmonitor.logic.plantToday
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

private fun lines(text: String) = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
private fun day(iso: String) = runCatching { LocalDate.parse(iso).format(DateTimeFormatter.ofPattern("d MMM yyyy", Locale.US)) }.getOrDefault(iso)
private const val CAL_SOON_DAYS = 30L

/** Admins: who signs the documents, the equipment to choose from, the emergency numbers and the safety topics. */
@Composable
fun SetupCard(api: Api) {
    var setup by remember { mutableStateOf<WorkSetup?>(null) }
    var open by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { (api.setup() as? ApiResult.Ok)?.let { setup = it.value } }
    val now = setup
    if (open && now != null) SetupDialog(api, now, onDismiss = { open = false }) { setup = it; open = false }
    PlainCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Work setup", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            TextButton(enabled = now != null, onClick = { open = true }) { Text("Edit") }
        }
        Text(
            if (now == null) "Loading"
            else "${now.equipment.size} equipment · ${now.safety.size} safety topics · documents signed by ${now.author.ifBlank { "nobody" }}",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        // Calibrations that are over, or will be within a month.
        val limit = plantToday().plusDays(CAL_SOON_DAYS).toString()
        val due = now?.equipmentInfo.orEmpty().filter { it.value.calDue.isNotEmpty() && it.value.calDue <= limit }
        if (due.isNotEmpty()) Text(
            "Calibration: " + due.entries.joinToString(", ") { (name, info) ->
                "$name " + if (info.calDue < plantToday().toString()) "expired ${day(info.calDue)}" else "until ${day(info.calDue)}"
            },
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error,
        )
    }
}

/** One piece of equipment while it is edited. */
private data class ToolDraft(val name: String, val serial: String, val calDue: String)

/** One safety topic while it is edited: its lists are text, a line each. */
private data class TopicDraft(val key: String, val title: String, val applies: List<String>, val rules: String, val dpi: String)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SetupDialog(api: Api, setup: WorkSetup, onDismiss: () -> Unit, onSaved: (WorkSetup) -> Unit) {
    val scope = rememberCoroutineScope()
    var author by remember { mutableStateOf(setup.author) }
    var equipment by remember {
        mutableStateOf(setup.equipment.map { name -> setup.equipmentInfo[name].let { ToolDraft(name, it?.serial.orEmpty(), it?.calDue.orEmpty()) } })
    }
    var dateFor by remember { mutableStateOf<Int?>(null) }          // the equipment whose calibration day is being picked
    var emergency by remember { mutableStateOf(setup.emergency.joinToString("\n")) }
    var topics by remember {
        mutableStateOf(setup.safety.map { TopicDraft(it.key, it.title, it.applies, it.rules.joinToString("\n"), it.dpi.joinToString("\n")) })
    }
    var openTopic by remember { mutableStateOf<Int?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val small = MaterialTheme.typography.bodySmall
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    // What a topic can apply to: the kinds of work and the plant parts of the plan form.
    val marks = KINDS.map { it.lowercase() to it } + listOf("trackers" to "Trackers") + PARTS

    fun save() {
        saving = true
        scope.launch {
            val listed = equipment.filter { it.name.isNotBlank() }
            val result = api.saveSetup(WorkSetup(
                author = author.trim(), equipment = listed.map { it.name.trim() }, emergency = lines(emergency),
                safety = topics.filter { it.title.isNotBlank() }.map { SafetyTopic(it.key, it.title.trim(), it.applies, lines(it.rules), lines(it.dpi)) },
                equipmentInfo = listed.associate { it.name.trim() to EquipmentInfo(it.serial.trim(), it.calDue) },
            ))
            if (result is ApiResult.Ok) onSaved(result.value) else error = "Not saved. Check the connection and try again."
            saving = false
        }
    }

    dateFor?.let { i ->
        fun set(due: String) { equipment = equipment.toMutableList().also { it[i] = it[i].copy(calDue = due) }; dateFor = null }
        val state = rememberDatePickerState(equipment[i].calDue.takeIf { it.isNotEmpty() }
            ?.let { runCatching { LocalDate.parse(it).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() }.getOrNull() })
        DatePickerDialog(
            onDismissRequest = { dateFor = null },
            confirmButton = {
                TextButton(onClick = {
                    set(state.selectedDateMillis?.let { Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate().toString() }.orEmpty())
                }) { Text("OK") }
            },
            dismissButton = { TextButton(onClick = { set("") }) { Text("No date") } },
        ) { DatePicker(state) }
    }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize().ambient(), color = Color.Transparent, contentColor = MaterialTheme.colorScheme.onBackground) {
            Column(Modifier.imePadding()) {
                Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onDismiss) { Text("Cancel") }
                    Text("Work setup", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
                    Button(onClick = ::save, enabled = !saving) { Text("Save") }
                }
                HorizontalDivider()
                error?.let { Text(it, Modifier.padding(start = 16.dp, top = 8.dp, end = 16.dp), color = MaterialTheme.colorScheme.error) }
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    OutlinedTextField(author, { author = it.take(80) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Documents signed by") })
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Equipment", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        TextButton(onClick = { equipment = equipment + ToolDraft("", "", "") }) { Text("Add") }
                    }
                    Text("Work that takes equipment books it from its start to its end.", style = small, color = quiet)
                    equipment.forEachIndexed { i, tool ->
                        fun change(new: ToolDraft) { equipment = equipment.toMutableList().also { it[i] = new } }
                        PlainCard {
                            OutlinedTextField(tool.name, { change(tool.copy(name = it.take(80))) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Name") })
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(tool.serial, { change(tool.copy(serial = it.take(60))) }, Modifier.weight(1f), singleLine = true, label = { Text("Serial number") })
                                PickField("Calibration until", tool.calDue.takeIf { it.isNotEmpty() }?.let(::day) ?: "No date", Modifier.weight(1f)) { dateFor = i }
                            }
                            if (tool.calDue.isNotEmpty() && tool.calDue < plantToday().toString()) Text("The calibration has expired", style = small, color = MaterialTheme.colorScheme.error)
                            for (b in setup.bookings[tool.name].orEmpty()) {
                                Text("Booked ${clock(b.start).orEmpty()} to ${clock(b.end).orEmpty()} · ${b.title.orEmpty()}" + b.who?.let { " · $it" }.orEmpty(), style = small, color = quiet)
                            }
                            TextButton(onClick = { equipment = equipment.filterIndexed { j, _ -> j != i } }) { Text("Remove") }
                        }
                    }
                    OutlinedTextField(emergency, { emergency = it }, Modifier.fillMaxWidth(), minLines = 2, label = { Text("Emergency numbers, one a line") })
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Safety topics", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                        TextButton(onClick = { topics = topics + TopicDraft("", "", emptyList(), "", ""); openTopic = topics.size - 1 }) { Text("Add") }
                    }
                    Text("A topic goes on the safety sheet of work with one of its kinds or plant parts.", style = small, color = quiet)
                    topics.forEachIndexed { i, topic ->
                        fun change(new: TopicDraft) { topics = topics.toMutableList().also { it[i] = new } }
                        PlainCard {
                            Column(Modifier.fillMaxWidth().clickable { openTopic = if (openTopic == i) null else i }) {
                                Text(topic.title.ifBlank { "New topic" }, fontWeight = FontWeight.SemiBold)
                                val to = topic.applies.map { key -> marks.firstOrNull { it.first == key }?.second ?: key }
                                Text("${lines(topic.rules).size} rules · ${lines(topic.dpi).size} protective items · " +
                                    if (to.isEmpty()) "every work" else to.joinToString(", "), style = small, color = quiet)
                            }
                            if (openTopic == i) {
                                OutlinedTextField(topic.title, { change(topic.copy(title = it.take(120))) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Title") })
                                MultiPick("Applies to", marks, topic.applies, { change(topic.copy(applies = it)) }, empty = "Every work")
                                OutlinedTextField(topic.rules, { change(topic.copy(rules = it)) }, Modifier.fillMaxWidth(), minLines = 3, label = { Text("Rules, one a line") })
                                OutlinedTextField(topic.dpi, { change(topic.copy(dpi = it)) }, Modifier.fillMaxWidth(), minLines = 2, label = { Text("Protective equipment, one a line") })
                                TextButton(onClick = { topics = topics.filterIndexed { j, _ -> j != i }; openTopic = null }) { Text("Remove topic") }
                            }
                        }
                    }
                }
            }
        }
    }
}
