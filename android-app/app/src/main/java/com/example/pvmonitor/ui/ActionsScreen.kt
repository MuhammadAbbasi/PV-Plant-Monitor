package com.example.pvmonitor.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.pvmonitor.data.Alert
import com.example.pvmonitor.data.AlertsResponse
import com.example.pvmonitor.data.Api
import com.example.pvmonitor.data.ApiResult
import com.example.pvmonitor.data.Contract
import com.example.pvmonitor.data.ContractTask
import com.example.pvmonitor.data.Person
import com.example.pvmonitor.data.PlannedAction
import com.example.pvmonitor.data.PlannedActions
import com.example.pvmonitor.data.WorkSetup
import com.example.pvmonitor.logic.clock
import com.example.pvmonitor.logic.groupAlerts
import com.example.pvmonitor.logic.identity
import com.example.pvmonitor.logic.alertLines
import com.example.pvmonitor.logic.infoGroups
import com.example.pvmonitor.logic.inverterRanges
import com.example.pvmonitor.logic.kindOfTask
import com.example.pvmonitor.logic.open
import com.example.pvmonitor.logic.parseTime
import com.example.pvmonitor.logic.partOfSection
import com.example.pvmonitor.logic.plain
import com.example.pvmonitor.logic.plannedState
import com.example.pvmonitor.logic.plannedWhen
import com.example.pvmonitor.logic.plantNow
import com.example.pvmonitor.logic.plantToday
import com.example.pvmonitor.logic.serverTime
import com.example.pvmonitor.logic.sortAlerts
import com.example.pvmonitor.logic.sortPlanned
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

private const val NOT_SAVED = "Not saved. Check the connection and try again."

/** Marks alerts for every phone, then reloads; [failed] holds the reason when the server did not take it. */
@Composable
fun rememberMarker(api: Api, onDone: () -> Unit): Pair<(List<Alert>, String, Int?) -> Unit, String?> {
    val scope = rememberCoroutineScope()
    var failed by remember { mutableStateOf<String?>(null) }
    val mark: (List<Alert>, String, Int?) -> Unit = { alerts, action, hours ->
        scope.launch {
            val results = alerts.groupBy { it.plant }.map { (plant, list) -> api.markAlerts(plant, list.map { it.id }, action, hours) }
            failed = if (results.all { it is ApiResult.Ok }) null else NOT_SAVED
            onDone()
        }
    }
    return mark to failed
}

/**
 * What needs someone: alerts to act on at once, the work people planned themselves (or alerts they kept as work),
 * alerts still to schedule, then what is finished. Alerts close on their own when the fault goes; planned work is closed by hand.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ActionsScreen(alerts: Loaded<AlertsResponse>, api: Api, plants: List<String>, onRefresh: () -> Unit, onPlant: (String) -> Unit) {
    val (mark, failed) = rememberMarker(api, onRefresh)
    val scope = rememberCoroutineScope()
    var planned by remember { mutableStateOf<List<PlannedAction>?>(null) }
    var planFailed by remember { mutableStateOf(false) }
    var planFor by remember { mutableStateOf<List<Alert>?>(null) }   // empty: work of one's own
    var tab by rememberSaveable { mutableStateOf(0) }                 // 0 current, 1 past, 2 contract
    var contracts by remember { mutableStateOf(emptyMap<String, Contract>()) }
    var contractPlant by rememberSaveable { mutableStateOf<String?>(null) }
    var picked by rememberSaveable { mutableStateOf(setOf<String>()) }   // contract tasks chosen for a visit
    var allTasks by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf<String?>(null) }      // none: the search field is closed
    var planTasks by remember { mutableStateOf(emptyList<ContractTask>()) }
    LaunchedEffect(alerts.value) { (api.actions() as? ApiResult.Ok)?.let { planned = it.value.actions } }
    // Reloaded with the planned work: closing work moves the due dates.
    LaunchedEffect(plants, planned) {
        contracts = plants.mapNotNull { p -> (api.contract(p) as? ApiResult.Ok)?.value?.takeIf { it.tasks.isNotEmpty() }?.let { p to it } }.toMap()
    }
    val me = Account.me
    var people by remember { mutableStateOf(emptyList<Person>()) }      // who work can be given to
    LaunchedEffect(me.can("plan")) {
        if (me.can("plan")) (api.people() as? ApiResult.Ok)?.let { got -> people = got.value.users.filter { !it.disabled } }
    }
    // Every change to planned work answers with the new list.
    val act: (suspend () -> ApiResult<PlannedActions>) -> Unit = { call ->
        scope.launch {
            val result = call()
            planFailed = result !is ApiResult.Ok
            if (result is ApiResult.Ok) planned = result.value.actions
        }
    }
    planFor?.let { about ->
        PlanDialog(api, plants, about, planTasks, contractPlant, onDismiss = { planFor = null; planTasks = emptyList() }) {
            planned = it
            planFor = null
            if (planTasks.isNotEmpty()) { picked = emptySet(); tab = 0 }
            planTasks = emptyList()
            if (about.isNotEmpty()) onRefresh()
        }
    }
    val active = alerts.value?.active
    val todo = sortAlerts(active.orEmpty().filter { it.cls == "now" || it.cls == "plan" })
    val (open, handled) = todo.partition { it.open }
    val (work, finished) = sortPlanned(planned.orEmpty()).partition { it.doneAt == null }
    val done = finished.size + handled.size
    // Past appears with the first finished entry: the record of what was done, newest first.
    val contract = contracts[contractPlant] ?: contracts.values.firstOrNull()
    // The number after Contract is the overdue tasks. Short labels: three tabs share a phone's width.
    val tabs = listOfNotNull(0 to "Current", (1 to "Past · $done").takeIf { done > 0 },
        contract?.let { c -> 2 to "Contract" + c.tasks.count { it.state == "late" }.let { if (it > 0) " · $it" else "" } })
    val shown = tab.takeIf { t -> tabs.any { it.first == t } } ?: 0
    val choosing = shown == 2 && contract != null && picked.isNotEmpty() && me.can("plan")
    Box(Modifier.fillMaxSize()) {
    ScreenList(alerts.loading, onRefresh) {
        pollError(null, alerts.error)?.let { item { ErrorBanner(it, onRefresh) } }
        (failed ?: NOT_SAVED.takeIf { planFailed })?.let { item { Notice(it) } }
        if (tabs.size > 1) item(key = "tabs") {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                tabs.forEachIndexed { i, (value, label) ->
                    SegmentedButton(selected = shown == value, onClick = { tab = value }, shape = SegmentedButtonDefaults.itemShape(i, tabs.size),
                        icon = {}) { Text(label, maxLines = 1) }
                }
            }
        }
        fun tasksOf(plant: String) = contracts[plant]?.tasks.orEmpty().associateBy { it.id }
        if (shown == 2 && contract != null) {
            item(key = "contract-top") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (contracts.size > 1) for (p in contracts.keys) {
                            FilterChip(selected = contract.plant == p, onClick = { contractPlant = p; picked = emptySet() }, label = { Text(plantName(p)) })
                        }
                        FilterChip(selected = !allTasks, onClick = { allTasks = false }, label = { Text("Due") })
                        FilterChip(selected = allTasks, onClick = { allTasks = true }, label = { Text("All ${contract.tasks.size}") })
                        // The tasks done at every visit to the site, ticked or unticked together.
                        if (me.can("plan") && contract.everyVisit.isNotEmpty()) {
                            val every = picked.containsAll(contract.everyVisit)
                            FilterChip(selected = every, onClick = { picked = if (every) picked - contract.everyVisit.toSet() else picked + contract.everyVisit },
                                label = { Text("Every visit · ${contract.everyVisit.size}") })
                        }
                        IconButton(onClick = { query = if (query == null) "" else null }) {
                            Icon(if (query == null) Icons.Filled.Search else Icons.Filled.Close, if (query == null) "Search the tasks" else "Close the search")
                        }
                    }
                    query?.let { q ->
                        OutlinedTextField(q, { query = it.take(60) }, Modifier.fillMaxWidth(), singleLine = true,
                            placeholder = { Text("Search all ${contract.tasks.size} tasks") })
                    }
                }
            }
            // A search looks through every task, due or not: its number, words, section, tool and company.
            val words = query.orEmpty().trim().split(' ').filter { it.isNotEmpty() }
            val found = if (words.isEmpty()) contract else contract.copy(tasks = contract.tasks.filter { t ->
                val text = listOf(t.id, t.text, t.section, t.note, t.kind, t.tool, t.company).joinToString(" ")
                words.all { text.contains(it, ignoreCase = true) }
            })
            if (words.isNotEmpty() && found.tasks.isEmpty()) item { EmptyState("No task matches", good = false) }
            else if (words.isEmpty() && !allTasks && contract.tasks.none { it.state in DUE }) item { EmptyState("Nothing is due in the next 14 days", good = true) }
            contractItems(found, picked, allTasks || words.isNotEmpty()) { id -> if (me.can("plan")) picked = if (id in picked) picked - id else picked + id }
            if (choosing) item(key = "contract-bar-room") { Spacer(Modifier.height(64.dp)) }
            return@ScreenList
        }
        if (shown == 1) {
            for (w in finished.sortedByDescending { it.doneAt }) item(key = "w" + w.id) { PlannedRow(w, false, api, people, tasksOf(w.plant), act) }
            for (g in groupAlerts(handled)) item(key = identity(g.first()) + "handled") {
                AlertRow(g, "Open plant", actions = {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val h = g.first().handled
                        if (me.can("alerts")) TextButton(onClick = { mark(g, "reopen", null) }) { Text("Reopen") }
                        Text(
                            if (h?.action == "later") "Postponed until ${clock(h.until) ?: "later"}" else "Done ${clock(h?.at).orEmpty()}",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }) { onPlant(g.first().plant) }
            }
            return@ScreenList
        }
        fun inWork(group: List<Alert>) = work.any { w -> group.any { it.plant == w.plant && it.id == w.alert?.id } }

        fun alertSection(cls: String, title: String) {
            val groups = infoGroups(open.filter { it.cls == cls })   // one card per plant and kind of problem
            if (groups.isEmpty()) return
            item(key = cls) { Text("$title · ${groups.size}", style = MaterialTheme.typography.titleMedium) }
            for (g in groups) item(key = identity(g.first())) {
                AlertRow(g, "Open plant", actions = { MarkButtons(g, mark, inWork(g)) { planFor = g } }) { onPlant(g.first().plant) }
            }
        }
        alertSection("now", "Act now")
        item(key = "work") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text((if (me.can("plan")) "Planned work" else "My tasks") + if (work.isEmpty()) "" else " · ${work.size}",
                    Modifier.weight(1f).padding(vertical = 8.dp), style = MaterialTheme.typography.titleMedium)
                if (me.can("plan")) TextButton(onClick = { planFor = emptyList() }) { Text("Add") }
            }
        }
        if (work.isEmpty()) item(key = "workhint") {
            Text(
                if (me.can("plan")) "Work you plan yourself: mowing, cleaning, thermography, tests, repairs. And alerts you keep to deal with."
                else "Work assigned to you appears here.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        for (w in work) item(key = "w" + w.id) {
            PlannedRow(w, w.alert != null && active != null && active.none { it.plant == w.plant && it.id == w.alert.id }, api, people, tasksOf(w.plant), act)
        }
        alertSection("plan", "To schedule")
        if (active == null) item { NoValueYet(alerts.error) }
        else if (open.isEmpty()) item { EmptyState("No alert needs action", good = alerts.error == null) }

    }
    // What is ticked stays in reach at the bottom, like a shop's basket, however far the list is scrolled.
    if (choosing && contract != null) Surface(
        Modifier.align(Alignment.BottomCenter).padding(16.dp).widthIn(max = 608.dp).fillMaxWidth(),
        shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.primaryContainer, shadowElevation = 8.dp,
    ) {
        Row(Modifier.padding(start = 16.dp, top = 8.dp, end = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (picked.size == 1) "1 task" else "${picked.size} tasks", Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
            TextButton(onClick = { picked = emptySet() }) { Text("Clear") }
            Button(onClick = {
                contractPlant = contract.plant
                planTasks = contract.tasks.filter { it.id in picked }
                planFor = emptyList()
            }) { Text("Plan visit") }
        }
    }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MarkButtons(group: List<Alert>, mark: (List<Alert>, String, Int?) -> Unit, inWork: Boolean, onPlan: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    FlowRow(itemVerticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val me = Account.me
        if (me.can("alerts")) TextButton(onClick = { mark(group, "done", null) }) { Text("Done") }
        if (me.can("alerts")) Box {
            TextButton(onClick = { menu = true }) { Text("Later") }
            DropdownMenu(menu, onDismissRequest = { menu = false }) {
                for ((label, hours) in listOf("In 1 hour" to 1, "In 4 hours" to 4, "Tomorrow" to 24, "In 3 days" to 72)) {
                    DropdownMenuItem(text = { Text(label) }, onClick = { menu = false; mark(group, "later", hours) })
                }
            }
        }
        if (inWork) Text("In planned work", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        else if (me.can("plan")) TextButton(onClick = onPlan) { Text("Plan") }
    }
}

// Allegato 2.1.33, Tabella 2: hours until someone must be on site.
private val PRIORITIES = listOf("critical" to "Critical · 2 h", "high" to "High · 4 h", "medium" to "Medium · 8 h", "low" to "Low · 24 h")
internal val KINDS = listOf("Inspection", "Cleaning", "Thermography", "Efficiency check", "Test", "Mowing", "Repair", "Replacement", "Monitoring", "Report")
// The plant parts work can be on, after the sections of the contract's task table.
internal val PARTS = listOf(
    "panels" to "Panels", "strings" to "Strings", "structures" to "Structures", "string_boxes" to "String boxes", "inverters" to "Inverters",
    "lv_panels" to "LV panels", "transformers" to "Transformers", "mv_panels" to "MV switchgear", "cabins" to "Cabins", "cables" to "Cables",
    "meteo" to "Weather station", "meters" to "Meters", "cctv" to "CCTV and security", "grounds" to "Roads, fence, vegetation",
    "aux" to "Auxiliary and IT", "monitoring" to "Monitoring system",
)
private val PART_HINTS = mapOf("inverters" to "TX1-01, TX1-05", "strings" to "TX1-01 MPPT 3A", "panels" to "Area 1, rows 4 to 9", "cabins" to "TX2")
private fun partName(key: String) = if (key == "trackers") "Trackers" else PARTS.firstOrNull { it.first == key }?.second ?: key

/** Title, when, what and who; tapped, the whole text, the alert it came from and its comments and photos. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlannedRow(
    work: PlannedAction, cleared: Boolean, api: Api, people: List<Person>, tasks: Map<String, ContractTask>,
    act: (suspend () -> ApiResult<PlannedActions>) -> Unit,
) {
    val canPlan = Account.me.can("plan")
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var assigning by remember { mutableStateOf(false) }
    var closing by remember { mutableStateOf(false) }
    var reportState by remember { mutableStateOf("") }      // "", loading, failed, or what went wrong with the safety sheet
    if (closing) CloseDialog(work, tasks, onDismiss = { closing = false }) { report ->
        closing = false
        act { api.closeAction(work.id, report) }
    }
    var expanded by rememberSaveable(work.id) { mutableStateOf(false) }
    val small = MaterialTheme.typography.bodySmall
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Card(onClick = { expanded = !expanded }, modifier = Modifier.fillMaxWidth(), colors = cardColors(), border = glassBorder()) {
        Column(Modifier.padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = 4.dp).animateContentSize()) {
            if (work.plant.isNotBlank()) Text(plantName(work.plant), style = MaterialTheme.typography.titleSmall)
            Text(work.title, fontWeight = FontWeight.SemiBold)
            val kinds = work.kinds.joinToString(" · ")
            if (kinds.isNotEmpty() && !kinds.equals(work.title.replace(", ", " · "), ignoreCase = true)) {
                Text(kinds, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            }
            if (work.doneAt != null) {
                Text("Done ${clock(work.doneAt).orEmpty()}" + work.doneBy?.let { " by $it" }.orEmpty(), style = small, color = quiet)
            } else {
                val state = plannedState(work.start, work.end)
                Text(
                    plannedWhen(work.start, work.end).ifEmpty { "No time set" } +
                        when (state) { "now" -> " · in progress"; "late" -> " · overdue"; else -> "" },
                    style = small,
                    color = when (state) { "now" -> MaterialTheme.colorScheme.primary; "late" -> MaterialTheme.colorScheme.error; else -> quiet },
                )
            }
            work.priority?.let { p ->
                Text("${p.replaceFirstChar { it.uppercase() }} priority" + work.siteBy?.let { " · on site by ${clock(it).orEmpty()}" }.orEmpty(),
                    style = small, color = if (work.doneAt == null) MaterialTheme.colorScheme.error else quiet)
            }
            work.trackers?.takeIf { it.size == 2 }?.let { Text("Trackers ${it[0]}–${it[1]}", style = small, color = quiet) }
            if (work.tasks.isNotEmpty()) {
                if (expanded && work.report == null) for (id in work.tasks) Text("$id · ${tasks[id]?.text.orEmpty()}", style = small, color = quiet, maxLines = 2, overflow = TextOverflow.Ellipsis)
                else if (work.report == null) Text("${work.tasks.size} contract tasks", style = small, color = quiet)
            }
            if (work.on.isNotEmpty()) {
                Text(work.on.entries.joinToString(" · ") { (key, which) -> partName(key) + if (which.isBlank()) "" else ": $which" },
                    style = small, color = quiet, maxLines = if (expanded) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis)
            }
            if (work.tools.isNotEmpty()) {
                Text("Equipment: " + work.tools.joinToString(", "), style = small, color = quiet, maxLines = if (expanded) Int.MAX_VALUE else 1, overflow = TextOverflow.Ellipsis)
            }
            if (work.detail.isNotBlank()) {
                Text(work.detail, Modifier.padding(top = 4.dp), maxLines = if (expanded) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis)
            }
            if (expanded) work.alert?.let { Text(plain(it.message), Modifier.padding(top = 4.dp), style = small, color = quiet) }
            if (cleared) Text("The alert has cleared", Modifier.padding(top = 4.dp), style = small, color = quiet)
            val who = work.assigneeName ?: work.assignee
            if (who != null || canPlan) Text(who?.let { "Assigned to $it" } ?: "Not assigned", Modifier.padding(top = 4.dp), style = small, color = quiet)
            if (expanded) work.report?.let { ReportLines(it) }
            if (reportState == "failed") Text("The report could not be downloaded", style = small, color = MaterialTheme.colorScheme.error)
            else if (reportState.isNotEmpty() && reportState != "loading") Text(reportState, style = small, color = MaterialTheme.colorScheme.error)
            if (expanded) {
                TaskThread(work, api, act)
            } else if (work.comments.isNotEmpty()) {
                val shots = work.comments.count { it.photo != null }
                val words = work.comments.size - shots
                Text(listOfNotNull("$words comments".takeIf { words > 0 }, "$shots photos".takeIf { shots > 0 }).joinToString(" · "), style = small, color = quiet)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { if (work.doneAt == null) closing = true else act { api.markAction(work.id, "reopen") } }) {
                    Text(if (work.doneAt == null) "Done" else "Reopen")
                }
                if (work.doneAt != null) TextButton(enabled = reportState != "loading", onClick = {
                    reportState = "loading"
                    scope.launch { reportState = if (openReport(context, api, work)) "" else "failed" }
                }) { Text(if (reportState == "loading") "Preparing" else "Report") }
                // Rules, protective equipment, tools and the checklist of this work, to send to who does it.
                if (work.doneAt == null) TextButton(enabled = reportState != "loading", onClick = {
                    reportState = "loading"
                    scope.launch { reportState = openSafety(context, api, work).orEmpty() }
                }) { Text(if (reportState == "loading") "Preparing" else "Safety sheet") }
                if (canPlan && expanded) Box {
                    TextButton(onClick = { assigning = true }) { Text("Assign") }
                    DropdownMenu(assigning, onDismissRequest = { assigning = false }) {
                        for (p in people) DropdownMenuItem(text = { Text(p.name) }, onClick = { assigning = false; act { api.assignAction(work.id, p.username) } })
                        if (work.assignee != null) DropdownMenuItem(text = { Text("Nobody") }, onClick = { assigning = false; act { api.assignAction(work.id, null) } })
                        if (people.isEmpty()) DropdownMenuItem(text = { Text("No accounts yet. An admin adds people in Status.") }, onClick = { assigning = false })
                    }
                }
                if (canPlan && (expanded || work.doneAt != null)) TextButton(onClick = { act { api.markAction(work.id, "delete") } }) { Text("Delete") }
            }
        }
    }
}

/** A field that is chosen, not typed: it shows the value and opens a picker when tapped. */
@Composable
internal fun PickField(label: String, value: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(modifier) {
        OutlinedTextField(value, {}, Modifier.fillMaxWidth(), readOnly = true, singleLine = true, label = { Text(label) })
        Box(Modifier.matchParentSize().clickable(onClick = onClick))
    }
}

/** A drop-down that takes several of [choices]; [other], when given, is the tick of a last entry for one's own words. */
@Composable
internal fun MultiPick(
    label: String, choices: List<Pair<String, String>>, chosen: List<String>, onChange: (List<String>) -> Unit,
    other: Boolean? = null, empty: String = "Choose", onOther: () -> Unit = {},
) {
    var open by remember { mutableStateOf(false) }
    Box {
        val names = chosen.map { key -> choices.firstOrNull { it.first == key }?.second ?: key } + listOfNotNull("Other".takeIf { other == true })
        PickField(label, names.joinToString(", ").ifEmpty { empty }) { open = true }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            for ((key, name) in choices) DropdownMenuItem(
                text = { Text(name) }, leadingIcon = { Checkbox(key in chosen, onCheckedChange = null) },
                onClick = { onChange(if (key in chosen) chosen - key else chosen + key) },
            )
            if (other != null) DropdownMenuItem(text = { Text("Other") }, leadingIcon = { Checkbox(other, onCheckedChange = null) }, onClick = onOther)
            DropdownMenuItem(text = { Text("Close", color = MaterialTheme.colorScheme.primary) }, onClick = { open = false })
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TimeDialog(initial: LocalTime?, onDismiss: () -> Unit, onPick: (LocalTime?) -> Unit) {
    val state = rememberTimePickerState(initial?.hour ?: 8, initial?.minute ?: 0, is24Hour = true)
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton(onClick = { onPick(LocalTime.of(state.hour, state.minute)) }) { Text("OK") } },
        dismissButton = { TextButton(onClick = { onPick(null) }) { Text("No time") } },
        text = { TimePicker(state) },
    )
}

@Composable
private fun Heading(text: String) = Text(text, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)

/**
 * Plans work: of one's own when [about] is empty, else about those alerts, whose words the server keeps with the entry.
 * An alert planned for later is postponed until the work starts, so it comes back when it is due.
 * Work planned from contract [tasks] starts with their kinds and their parts of the plant.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun PlanDialog(
    api: Api, plants: List<String>, about: List<Alert>, tasks: List<ContractTask> = emptyList(), tasksPlant: String? = null,
    onDismiss: () -> Unit, onSaved: (List<PlannedAction>) -> Unit,
) {
    val first = about.firstOrNull()
    val scope = rememberCoroutineScope()
    var title by rememberSaveable {
        mutableStateOf(first?.let {
            listOfNotNull(if (about.size == 1) it.inverter else about.mapNotNull { a -> a.inverter }.distinct().size.let { n -> if (n > 1) "$n inverters" else "${about.size} alerts" }, it.type.replace('_', ' ').lowercase().replaceFirstChar { c -> c.uppercase() })
                .joinToString(" · ")
        } ?: if (tasks.isNotEmpty()) "Maintenance visit" else "")
    }
    var priority by rememberSaveable { mutableStateOf<String?>(null) }   // the contract's class of a fault
    var detail by rememberSaveable { mutableStateOf(when {
        about.size < 2 -> ""
        about.all { it.message == first?.message && it.tripTime == first?.tripTime } -> inverterRanges(about.mapNotNull { it.inverter })
        else -> alertLines(about).joinToString("\n").take(1000)   // every alert of the card with its time
    }) }
    var plant by rememberSaveable { mutableStateOf(first?.plant ?: tasksPlant?.takeIf { tasks.isNotEmpty() } ?: plants.firstOrNull().orEmpty()) }
    var day by rememberSaveable { mutableStateOf<String?>(null) }   // ISO date; none: no time set
    var from by rememberSaveable { mutableStateOf("") }             // HH:mm
    var to by rememberSaveable { mutableStateOf("") }
    var kinds by rememberSaveable { mutableStateOf(tasks.mapNotNull { kindOfTask(it.kind) }.distinct()) }
    var other by rememberSaveable { mutableStateOf(false) }         // a kind in one's own words
    var custom by rememberSaveable { mutableStateOf("") }
    var onWhat by rememberSaveable { mutableStateOf(tasks.mapNotNull { partOfSection(it.section) }.distinct()) }   // trackers and keys of PARTS
    var targets by rememberSaveable { mutableStateOf(mapOf<String, String>()) }
    var firstTracker by rememberSaveable { mutableStateOf("") }
    var lastTracker by rememberSaveable { mutableStateOf("") }
    var picking by remember { mutableStateOf(false) }
    var timeFor by remember { mutableStateOf<String?>(null) }       // from | to
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val today = plantToday()
    var people by remember { mutableStateOf(emptyList<Person>()) }
    var assignee by rememberSaveable { mutableStateOf<String?>(null) }
    var assigning by remember { mutableStateOf(false) }
    var setup by remember { mutableStateOf<WorkSetup?>(null) }      // the equipment an admin listed
    var tools by rememberSaveable { mutableStateOf(listOf<String>()) }
    LaunchedEffect(Unit) {
        (api.people() as? ApiResult.Ok)?.let { got -> people = got.value.users.filter { !it.disabled } }
        (api.setup() as? ApiResult.Ok)?.let { setup = it.value }
    }

    fun save() {
        val f = parseTime(from)
        val t = parseTime(to)
        val t1 = firstTracker.trim().toIntOrNull()
        val t2 = lastTracker.trim().toIntOrNull() ?: t1
        val tracked = plant == "plant1" && "trackers" in onWhat
        val trackers = if (t1 != null && t2 != null && tracked) t1..t2 else null
        val on = (onWhat - "trackers").associateWith { targets[it].orEmpty().trim() }
        val allKinds = kinds + listOfNotNull(custom.replace(',', ' ').trim().takeIf { other && it.isNotEmpty() })
        error = when {
            title.isBlank() && allKinds.isEmpty() -> "Pick the kind of work or write a title"
            t != null && f == null -> "Set the start time too"
            t != null && f != null && t < f -> "The end is before the start"
            tracked && (trackers == null || trackers.first < 1 || trackers.isEmpty()) ->
                "Write the trackers as numbers, first then last"
            trackers != null && f == null && day == null -> "Set when: the trackers are left alone only during the work"
            else -> null
        }
        if (error != null) return
        val date = day?.let(LocalDate::parse) ?: today.takeIf { f != null }
        val start = date?.atTime(f ?: LocalTime.MIDNIGHT)?.toString()
        val end = t?.let { date?.atTime(it)?.toString() }
        saving = true
        scope.launch {
            val result = api.addAction(title.trim(), detail.trim(), plant, start, end, first?.id, trackers, allKinds, on, assignee, tasks.map { it.id }, priority, tools)
            if (result is ApiResult.Ok) {
                val minutes = serverTime(start)?.let { Duration.between(plantNow(), it).toMinutes() } ?: 0
                if (minutes > 0) for ((p, list) in about.groupBy { it.plant }) {
                    api.markAlerts(p, list.map { it.id }, "later", ((minutes + 59) / 60).toInt().coerceAtMost(168))
                }
                onSaved(result.value.actions)
            } else {
                error = (result as? ApiResult.Failed)?.message ?: NOT_SAVED      // the server says when equipment is already booked
            }
            saving = false
        }
    }

    if (picking) {
        val state = rememberDatePickerState(day?.let { LocalDate.parse(it).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() })
        DatePickerDialog(
            onDismissRequest = { picking = false },
            confirmButton = {
                TextButton(onClick = {
                    state.selectedDateMillis?.let { day = Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate().toString() }
                    picking = false
                }) { Text("OK") }
            },
        ) { DatePicker(state) }
    }
    timeFor?.let { which ->
        TimeDialog(parseTime(if (which == "from") from else to), onDismiss = { timeFor = null }) { time ->
            val text = time?.format(DateTimeFormatter.ofPattern("HH:mm")).orEmpty()
            if (which == "from") from = text else to = text
            timeFor = null
        }
    }
    val small = MaterialTheme.typography.bodySmall
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    // The whole screen: the form is long, and a narrow dialog wrapped every row of it.
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize().ambient(), color = Color.Transparent, contentColor = MaterialTheme.colorScheme.onBackground) {
            Column(Modifier.imePadding()) {
                Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onDismiss) { Text("Cancel") }
                    Text(if (about.isEmpty()) "Plan work" else "Add to actions", Modifier.weight(1f),
                        style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
                    Button(onClick = ::save, enabled = !saving) { Text("Save") }
                }
                HorizontalDivider()
                error?.let { Text(it, Modifier.padding(start = 16.dp, top = 8.dp, end = 16.dp), color = MaterialTheme.colorScheme.error) }
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Heading("What")
                    MultiPick("Kind of work", KINDS.map { it to it }, kinds, { kinds = it }, other, onOther = { other = !other })
                    if (other) OutlinedTextField(custom, { custom = it.take(30) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Other kind of work") })
                    OutlinedTextField(title, { title = it.take(120) }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text(if (kinds.isEmpty() && !other) "Title" else "Title (optional)") })
                    OutlinedTextField(detail, { detail = it.take(1000) }, Modifier.fillMaxWidth(), label = { Text("Details") }, minLines = 2)
                    if (tasks.isNotEmpty()) Column {
                        var all by remember { mutableStateOf(false) }
                        Text("${tasks.size} contract tasks", style = MaterialTheme.typography.labelLarge)
                        for (t in if (all) tasks else tasks.take(4)) {
                            Text("${t.id.removePrefix("TSK-")} · ${t.text}", style = small, color = quiet, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        if (tasks.size > 4) TextButton(onClick = { all = !all }, contentPadding = PaddingValues(0.dp)) {
                            Text(if (all) "Show fewer" else "Show all ${tasks.size}")
                        }
                    }
                    if (about.isNotEmpty()) {
                        Text("Contract priority", style = MaterialTheme.typography.labelLarge)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            for ((value, label) in PRIORITIES) FilterChip(selected = priority == value,
                                onClick = { priority = if (priority == value) null else value }, label = { Text(label) })
                        }
                    }
                    Heading("Where")
                    if (about.isEmpty() && tasks.isEmpty() && plants.size > 1) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (p in plants) FilterChip(selected = plant == p, onClick = { plant = p }, label = { Text(plantName(p)) })
                    }
                    MultiPick("Part of the plant", (if (plant == "plant1") listOf("trackers" to "Trackers") else emptyList()) + PARTS, onWhat, { onWhat = it })
                    if (plant == "plant1" && "trackers" in onWhat) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val numbers = KeyboardOptions(keyboardType = KeyboardType.Number)
                            OutlinedTextField(firstTracker, { firstTracker = it.take(4) }, Modifier.weight(1f), label = { Text("Tracker from") },
                                singleLine = true, keyboardOptions = numbers)
                            OutlinedTextField(lastTracker, { lastTracker = it.take(4) }, Modifier.weight(1f), label = { Text("to") },
                                singleLine = true, keyboardOptions = numbers)
                        }
                        Text("During the work these trackers are not reported as stopped.", style = small, color = quiet)
                    }
                    for (key in onWhat - "trackers") {
                        OutlinedTextField(targets[key].orEmpty(), { targets = targets + (key to it.take(200)) }, Modifier.fillMaxWidth(),
                            label = { Text("${partName(key)}: which (optional)") }, placeholder = PART_HINTS[key]?.let { { Text(it) } }, singleLine = true)
                    }
                    setup?.equipment?.takeIf { it.isNotEmpty() }?.let { equipment ->
                        // Beside each name what stands in its way: the work that holds it next, a calibration that is over by then.
                        val onDay = day ?: today.toString()
                        MultiPick("Equipment", (equipment + tools).distinct().map { name ->
                            // With a day chosen: when it is taken that day. Without: the days it is taken, soonest first.
                            val all = setup?.bookings?.get(name).orEmpty()
                            val held = if (day != null) all.filter { it.start.take(10) <= onDay && onDay <= it.end.take(10) }
                                .joinToString(", ") { "${it.start.drop(11)} to ${it.end.drop(11)}" }.takeIf { it.isNotEmpty() }?.let { "taken that day $it" }
                            else all.map { LocalDate.parse(it.start.take(10)).format(DateTimeFormatter.ofPattern("d MMM", Locale.US)) }.distinct()
                                .takeIf { it.isNotEmpty() }?.let { days -> "taken " + days.take(4).joinToString(", ") + if (days.size > 4) " and more" else "" }
                            val late = setup?.equipmentInfo?.get(name)?.calDue?.takeIf { it.isNotEmpty() && it < onDay }?.let { "calibration expired" }
                            name to listOfNotNull(name, held, late).joinToString(" · ")
                        }, tools, { tools = it }, empty = "None")
                        Text("Equipment is booked for the time of the work; set the date and times to book it.", style = small, color = quiet)
                    }
                    Heading("When")
                    PickField("Date", day?.let { LocalDate.parse(it).format(DateTimeFormatter.ofPattern("EEE d MMM yyyy", Locale.US)) } ?: "No date") { picking = true }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for ((value, label) in listOf(today.toString() to "Today", today.plusDays(1).toString() to "Tomorrow", null to "No date")) {
                            FilterChip(selected = day == value, onClick = { day = value }, label = { Text(label) })
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PickField("From", from.ifEmpty { "No time" }, Modifier.weight(1f)) { timeFor = "from" }
                        PickField("To", to.ifEmpty { "No time" }, Modifier.weight(1f)) { timeFor = "to" }
                    }
                    Heading("Who")
                    Box {
                        PickField("Assign to", people.firstOrNull { it.username == assignee }?.name ?: "Nobody yet") { assigning = true }
                        DropdownMenu(assigning, onDismissRequest = { assigning = false }) {
                            for (p in people) DropdownMenuItem(text = { Text(p.name) }, onClick = { assignee = p.username; assigning = false })
                            DropdownMenuItem(text = { Text("Nobody yet") }, onClick = { assignee = null; assigning = false })
                        }
                    }
                    if (people.isEmpty()) Text("No accounts yet. An admin adds people in Status.", style = small, color = quiet)
                }
            }
        }
    }
}
