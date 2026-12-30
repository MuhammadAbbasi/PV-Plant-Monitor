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
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import com.example.pvmonitor.data.SafetyTopic
import com.example.pvmonitor.data.WorkSetup
import kotlinx.coroutines.launch

private fun lines(text: String) = text.lines().map { it.trim() }.filter { it.isNotEmpty() }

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
    }
}

/** One safety topic while it is edited: its lists are text, a line each. */
private data class TopicDraft(val key: String, val title: String, val applies: List<String>, val rules: String, val dpi: String)

@Composable
private fun SetupDialog(api: Api, setup: WorkSetup, onDismiss: () -> Unit, onSaved: (WorkSetup) -> Unit) {
    val scope = rememberCoroutineScope()
    var author by remember { mutableStateOf(setup.author) }
    var equipment by remember { mutableStateOf(setup.equipment.joinToString("\n")) }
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
            val result = api.saveSetup(WorkSetup(author.trim(), lines(equipment), lines(emergency),
                topics.filter { it.title.isNotBlank() }.map { SafetyTopic(it.key, it.title.trim(), it.applies, lines(it.rules), lines(it.dpi)) }))
            if (result is ApiResult.Ok) onSaved(result.value) else error = "Not saved. Check the connection and try again."
            saving = false
        }
    }

    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.imePadding()) {
                Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onDismiss) { Text("Cancel") }
                    Text("Work setup", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
                    Button(onClick = ::save, enabled = !saving) { Text("Save") }
                }
                HorizontalDivider()
                error?.let { Text(it, Modifier.padding(start = 16.dp, top = 8.dp, end = 16.dp), color = MaterialTheme.colorScheme.error) }
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(author, { author = it.take(80) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Documents signed by") })
                    OutlinedTextField(equipment, { equipment = it }, Modifier.fillMaxWidth(), minLines = 3, label = { Text("Equipment, one a line") })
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
