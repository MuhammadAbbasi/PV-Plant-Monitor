package com.example.pvmonitor.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.example.pvmonitor.data.Api
import com.example.pvmonitor.data.Contract
import com.example.pvmonitor.data.ContractTask
import com.example.pvmonitor.data.PlannedAction
import com.example.pvmonitor.data.WorkReport
import com.example.pvmonitor.logic.clock
import com.example.pvmonitor.logic.dueWords
import com.example.pvmonitor.logic.parseTime
import com.example.pvmonitor.logic.plantToday
import com.example.pvmonitor.logic.serverTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

private val GROUPS = listOf(
    "late" to "Overdue", "soon" to "Due within 14 days", "never" to "Never done", "ok" to "On track",
    "daily" to "Every day, from remote", "none" to "Not scheduled",
)
internal val DUE = setOf("late", "soon")

private fun day(iso: String?): String? =
    iso?.let { runCatching { LocalDate.parse(it).format(DateTimeFormatter.ofPattern("d MMM yyyy", Locale.US)) }.getOrNull() }

/** The contract's tasks, the most urgent group first; [all] also shows what is not due. Tapping a task picks it for a visit. */
internal fun LazyListScope.contractItems(contract: Contract, picked: Set<String>, all: Boolean, toggle: (String) -> Unit) {
    for ((state, title) in GROUPS) {
        if (!all && state !in DUE) continue
        val tasks = contract.tasks.filter { it.state == state }.sortedBy { it.left ?: 0 }
        if (tasks.isEmpty()) continue
        item(key = "contract-$state") { Text("$title · ${tasks.size}", style = MaterialTheme.typography.titleMedium) }
        for (t in tasks) item(key = "contract" + t.id) { ContractRow(t, t.id in picked) { toggle(t.id) } }
    }
}

@Composable
private fun ContractRow(task: ContractTask, picked: Boolean, onClick: () -> Unit) {
    val small = MaterialTheme.typography.bodySmall
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth(), colors = cardColors(), border = glassBorder()) {
        Row(Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(listOf(task.id, task.freq, task.company).filter { it.isNotBlank() }.joinToString(" · "),
                    style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                Text(task.text, maxLines = 3, overflow = TextOverflow.Ellipsis)
                val due = dueWords(task.state, task.left)
                if (due.isNotEmpty()) Text(due, style = small, color = if (task.state == "late") MaterialTheme.colorScheme.error else quiet)
                listOfNotNull(day(task.last)?.let { "Last $it" }, task.tool.takeIf { it.isNotBlank() }?.let { "Tool: $it" })
                    .takeIf { it.isNotEmpty() }?.let { Text(it.joinToString(" · "), style = small, color = quiet) }
            }
            Checkbox(checked = picked, onCheckedChange = { onClick() })
        }
    }
}

private val STATUSES = listOf("Completato" to "Done", "Parziale / Richiede follow-up" to "Partial", "In attesa" to "Waiting")
private val TYPES = listOf("ordinary" to "Ordinary", "extraordinary" to "Extraordinary")
private val ORIGINS = listOf("preventive" to "Preventive", "predictive" to "Predictive", "fault" to "Fault")

/**
 * The closing report of one piece of work: what was found, the contract tasks done, the time the plant or a part of it
 * was out of service and what was spent. Every field may stay empty; [close] gets the report as the server takes it.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CloseDialog(work: PlannedAction, tasks: Map<String, ContractTask>, onDismiss: () -> Unit, close: (JsonObject) -> Unit) {
    var status by rememberSaveable { mutableStateOf(mapOf<String, String>()) }
    var notes by rememberSaveable { mutableStateOf(mapOf<String, String>()) }
    var found by rememberSaveable { mutableStateOf("") }
    var cause by rememberSaveable { mutableStateOf("") }
    var type by rememberSaveable { mutableStateOf("") }
    var origin by rememberSaveable { mutableStateOf(if (work.alert != null) "fault" else "") }
    var down by rememberSaveable { mutableStateOf(false) }
    var from by rememberSaveable { mutableStateOf("") }
    var to by rememberSaveable { mutableStateOf("") }
    var what by rememberSaveable { mutableStateOf("") }
    var cost by rememberSaveable { mutableStateOf("") }
    var extra by rememberSaveable { mutableStateOf(false) }
    var who by rememberSaveable { mutableStateOf(Account.me.name) }
    var error by remember { mutableStateOf<String?>(null) }

    fun save() {
        val f = parseTime(from)
        val t = parseTime(to)
        val amount = cost.trim().replace(',', '.').takeIf { it.isNotEmpty() }
        error = when {
            down && (f == null || t == null) -> "Write the out-of-service times as 10:15 (24 hours)"
            down && t!! < f!! -> "The out-of-service end is before its start"
            amount != null && amount.toDoubleOrNull() == null -> "Write the expense as a number"
            else -> null
        }
        if (error != null) return
        // The day the work was planned for; today when it had no day or was planned for later.
        val date = serverTime(work.start)?.toLocalDate()?.takeIf { it <= plantToday() } ?: plantToday()
        close(buildJsonObject {
            put("found", found.trim())
            put("cause", cause.trim())
            put("type", type)
            put("origin", origin)
            if (down) {
                put("down_from", date.atTime(f!!).toString())
                put("down_to", date.atTime(t!!).toString())
                put("down_what", what.trim())
            }
            amount?.let { put("cost", it.toDouble()) }
            put("cost_extra", extra)
            put("who", who.trim())
            putJsonArray("tasks") {
                for (id in work.tasks) addJsonObject {
                    put("id", id)
                    put("status", status[id] ?: STATUSES[0].first)
                    put("note", notes[id].orEmpty().trim())
                }
            }
        })
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Close work") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                for (id in work.tasks) Column {
                    Text("$id · ${tasks[id]?.text.orEmpty()}", maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                    val now = status[id] ?: STATUSES[0].first
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for ((value, label) in STATUSES) FilterChip(selected = now == value, onClick = { status = status + (id to value) }, label = { Text(label) })
                    }
                    if (now != STATUSES[0].first) OutlinedTextField(notes[id].orEmpty(), { notes = notes + (id to it.take(300)) }, Modifier.fillMaxWidth(),
                        label = { Text("What is missing") }, singleLine = true)
                }
                OutlinedTextField(found, { found = it.take(2000) }, Modifier.fillMaxWidth(), label = { Text("Found and done") }, minLines = 2)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((value, label) in TYPES) FilterChip(selected = type == value, onClick = { type = if (type == value) "" else value }, label = { Text(label) })
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((value, label) in ORIGINS) FilterChip(selected = origin == value, onClick = { origin = if (origin == value) "" else value }, label = { Text(label) })
                }
                if (origin == "fault") OutlinedTextField(cause, { cause = it.take(2000) }, Modifier.fillMaxWidth(),
                    label = { Text("Cause, and how to prevent it") }, minLines = 2)
                FilterChip(selected = down, onClick = { down = !down }, label = { Text("Something was out of service") })
                if (down) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val numbers = KeyboardOptions(keyboardType = KeyboardType.Number)
                        OutlinedTextField(from, { from = it.take(5) }, Modifier.weight(1f), label = { Text("From") },
                            placeholder = { Text("10:00") }, singleLine = true, keyboardOptions = numbers)
                        OutlinedTextField(to, { to = it.take(5) }, Modifier.weight(1f), label = { Text("To") },
                            placeholder = { Text("10:45") }, singleLine = true, keyboardOptions = numbers)
                    }
                    OutlinedTextField(what, { what = it.take(200) }, Modifier.fillMaxWidth(), label = { Text("What was off") },
                        placeholder = { Text("Whole plant, TX1-05, trackers 32 to 69") }, singleLine = true)
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(cost, { cost = it.take(10) }, Modifier.weight(1f), label = { Text("Expenses, EUR") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal))
                    FilterChip(selected = extra, onClick = { extra = !extra }, label = { Text("Extra to contract") })
                }
                OutlinedTextField(who, { who = it.take(120) }, Modifier.fillMaxWidth(), label = { Text("On site") }, singleLine = true)
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { TextButton(onClick = ::save) { Text("Close work") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** What the closing report says, for the row of finished work. */
@Composable
internal fun ReportLines(report: WorkReport) {
    val small = MaterialTheme.typography.bodySmall
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    if (report.found.isNotBlank()) Text(report.found, Modifier.padding(top = 4.dp))
    if (report.cause.isNotBlank()) Text("Cause: ${report.cause}", style = small, color = quiet)
    val kind = listOfNotNull(TYPES.toMap()[report.type], ORIGINS.toMap()[report.origin]).joinToString(" · ")
    if (kind.isNotEmpty()) Text(kind, style = small, color = quiet)
    if (report.downFrom != null && report.downTo != null) {
        Text("Out of service ${clock(report.downFrom).orEmpty()} to ${clock(report.downTo).orEmpty()}" +
            report.downWhat.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty(), style = small, color = quiet)
    }
    report.cost?.let { Text("Expenses %.2f EUR".format(Locale.US, it) + if (report.costExtra) " · extra to contract" else " · in contract", style = small, color = quiet) }
    if (report.tasks.isNotEmpty()) {
        val done = report.tasks.count { it.status == STATUSES[0].first }
        Text("Contract tasks done: $done of ${report.tasks.size}", style = small, color = quiet)
    }
}

/** Downloads the Word report and offers it to the apps that can open or send it. False when it could not be had. */
internal suspend fun openReport(context: Context, api: Api, work: PlannedAction): Boolean =
    openDoc(context, api.report(work.id), "${work.doneAt.orEmpty().take(10)} ${plantName(work.plant)} report.docx".trim(), "Report")

/**
 * The safety sheet of work still to do: the PDF is saved in Downloads/GET and opened at once.
 * Answers what to tell the person when that did not go well, nothing when it did.
 */
internal suspend fun openSafety(context: Context, api: Api, work: PlannedAction): String? {
    val data = api.safety(work.id) ?: return "The safety sheet could not be downloaded"
    val name = "${(work.start ?: work.createdAt).orEmpty().take(10)} ${plantName(work.plant)} ${work.title}".trim()
        .replace(Regex("[\\\\/:*?\"<>|]"), " ").take(80) + " - safety sheet.pdf"
    val uri = withContext(Dispatchers.IO) {
        if (Build.VERSION.SDK_INT >= 29) {
            val entry = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "application/pdf")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/GET")
            }
            context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, entry)
                ?.also { saved -> context.contentResolver.openOutputStream(saved)?.use { it.write(data) } }
        } else {
            // ponytail: before Android 10 the Downloads folder needs a storage permission; there the sheet is only opened, from the app's own folder
            val file = File(context.cacheDir, "reports").apply { mkdirs() }.resolve(name).also { it.writeBytes(data) }
            FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        }
    } ?: return "The safety sheet could not be saved"
    return try {
        context.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/pdf").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        null
    } catch (e: ActivityNotFoundException) {
        "Saved in Downloads/GET. No app on this phone opens PDF files."
    }
}

private suspend fun openDoc(context: Context, data: ByteArray?, name: String, title: String): Boolean {
    data ?: return false
    val file = withContext(Dispatchers.IO) {
        File(context.cacheDir, "reports").apply { mkdirs(); listFiles()?.forEach { it.delete() } }.resolve(name).also { it.writeBytes(data) }
    }
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    val mime = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
    val send = Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    send.clipData = ClipData.newRawUri(name, uri)
    val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(send, title).putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(view)))
    return true
}
