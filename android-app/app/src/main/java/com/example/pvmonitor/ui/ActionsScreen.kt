package com.example.pvmonitor.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.pvmonitor.data.Alert
import com.example.pvmonitor.data.AlertsResponse
import com.example.pvmonitor.data.Api
import com.example.pvmonitor.data.ApiResult
import com.example.pvmonitor.data.Contract
import com.example.pvmonitor.data.ContractTask
import com.example.pvmonitor.data.Person
import com.example.pvmonitor.data.PlannedAction
import com.example.pvmonitor.data.PlannedActions
import com.example.pvmonitor.logic.clock
import com.example.pvmonitor.logic.groupAlerts
import com.example.pvmonitor.logic.identity
import com.example.pvmonitor.logic.inverterRanges
import com.example.pvmonitor.logic.open
import com.example.pvmonitor.logic.parseTime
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
    ScreenList(alerts.loading, onRefresh) {
        pollError(null, alerts.error)?.let { item { ErrorBanner(it, onRefresh) } }
        (failed ?: NOT_SAVED.takeIf { planFailed })?.let { item { Notice(it) } }
        val active = alerts.value?.active
        val todo = sortAlerts(active.orEmpty().filter { it.cls == "now" || it.cls == "plan" })
        val (open, handled) = todo.partition { it.open }
        val (work, finished) = sortPlanned(planned.orEmpty()).partition { it.doneAt == null }
        val done = finished.size + handled.size
        // Past appears with the first finished entry: the record of what was done, newest first.
        val contract = contracts[contractPlant] ?: contracts.values.firstOrNull()
        val tabs = listOfNotNull(0 to "Current", (1 to "Past · $done").takeIf { done > 0 },
            contract?.let { c -> 2 to "Contract" + c.tasks.count { it.state == "late" }.let { if (it > 0) " · $it late" else "" } })
        val shown = tab.takeIf { t -> tabs.any { it.first == t } } ?: 0
        if (tabs.size > 1) item(key = "tabs") {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                tabs.forEachIndexed { i, (value, label) ->
                    SegmentedButton(selected = shown == value, onClick = { tab = value }, shape = SegmentedButtonDefaults.itemShape(i, tabs.size)) { Text(label) }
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
                    }
                    if (me.can("plan")) Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { picked = picked + contract.everyVisit }) { Text("Add the every-visit tasks") }
                        if (picked.isNotEmpty()) TextButton(onClick = { picked = emptySet() }) { Text("Clear") }
                        Box(Modifier.weight(1f))
                        TextButton(enabled = picked.isNotEmpty(), onClick = {
                            contractPlant = contract.plant
                            planTasks = contract.tasks.filter { it.id in picked }
                            planFor = emptyList()
                        }) { Text("Plan ${picked.size}") }
                    }
                }
            }
            if (!allTasks && contract.tasks.none { it.state in DUE }) item { EmptyState("Nothing is due in the next 14 days", good = true) }
            contractItems(contract, picked, allTasks) { id -> if (me.can("plan")) picked = if (id in picked) picked - id else picked + id }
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
            val groups = groupAlerts(open.filter { it.cls == cls })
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
                    Modifier.weight(1f).padding(vertical = 12.dp), style = MaterialTheme.typography.titleMedium)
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
}

@Composable
private fun MarkButtons(group: List<Alert>, mark: (List<Alert>, String, Int?) -> Unit, inWork: Boolean, onPlan: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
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
private val KINDS = listOf("Mowing", "Cleaning", "Thermography", "Test", "Inspection", "Repair")
private val TARGETS = listOf("inverters" to "Inverters", "strings" to "Strings", "panels" to "Panels")
private val TARGET_HINTS = mapOf("inverters" to "TX1-01, TX1-05", "strings" to "TX1-01 MPPT 3A", "panels" to "Area 1, rows 4 to 9")

/** Title, when, what and who; tapped, the whole text, the alert it came from and its comments and photos. */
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
    var reportState by remember { mutableStateOf("") }      // "", loading, failed
    if (closing) CloseDialog(work, tasks, onDismiss = { closing = false }) { report ->
        closing = false
        act { api.closeAction(work.id, report) }
    }
    var expanded by rememberSaveable(work.id) { mutableStateOf(false) }
    val small = MaterialTheme.typography.bodySmall
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Card(onClick = { expanded = !expanded }, modifier = Modifier.fillMaxWidth(), colors = cardColors()) {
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
            for ((key, label) in TARGETS) work.on[key]?.let { Text("$label: $it", style = small, color = quiet) }
            if (work.detail.isNotBlank()) {
                Text(work.detail, Modifier.padding(top = 4.dp), maxLines = if (expanded) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis)
            }
            if (expanded) work.alert?.let { Text(plain(it.message), Modifier.padding(top = 4.dp), style = small, color = quiet) }
            if (cleared) Text("The alert has cleared", Modifier.padding(top = 4.dp), style = small, color = quiet)
            val who = work.assigneeName ?: work.assignee
            if (who != null || canPlan) Text(who?.let { "Assigned to $it" } ?: "Not assigned", Modifier.padding(top = 4.dp), style = small, color = quiet)
            if (expanded) work.report?.let { ReportLines(it) }
            if (reportState == "failed") Text("The report could not be downloaded", style = small, color = MaterialTheme.colorScheme.error)
            if (expanded) {
                TaskThread(work, api, act)
            } else if (work.comments.isNotEmpty()) {
                val shots = work.comments.count { it.photo != null }
                val words = work.comments.size - shots
                Text(listOfNotNull("$words comments".takeIf { words > 0 }, "$shots photos".takeIf { shots > 0 }).joinToString(" · "), style = small, color = quiet)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { if (work.doneAt == null) closing = true else act { api.markAction(work.id, "reopen") } }) {
                    Text(if (work.doneAt == null) "Done" else "Reopen")
                }
                if (work.doneAt != null) TextButton(enabled = reportState != "loading", onClick = {
                    reportState = "loading"
                    scope.launch { reportState = if (openReport(context, api, work)) "" else "failed" }
                }) { Text(if (reportState == "loading") "Preparing" else "Report") }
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

/**
 * Plans work: of one's own when [about] is empty, else about those alerts, whose words the server keeps with the entry.
 * An alert planned for later is postponed until the work starts, so it comes back when it is due.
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
            listOfNotNull(if (about.size == 1) it.inverter else "${about.size} inverters", it.type.replace('_', ' ').lowercase().replaceFirstChar { c -> c.uppercase() })
                .joinToString(" · ")
        } ?: if (tasks.isNotEmpty()) "Maintenance visit" else "")
    }
    var priority by rememberSaveable { mutableStateOf<String?>(null) }   // the contract's class of a fault
    var detail by rememberSaveable { mutableStateOf(if (about.size > 1) inverterRanges(about.mapNotNull { it.inverter }) else "") }
    var plant by rememberSaveable { mutableStateOf(first?.plant ?: tasksPlant?.takeIf { tasks.isNotEmpty() } ?: plants.firstOrNull().orEmpty()) }
    var day by rememberSaveable { mutableStateOf<String?>(null) }   // ISO date; none: no time set
    var from by rememberSaveable { mutableStateOf("") }
    var to by rememberSaveable { mutableStateOf("") }
    var kinds by rememberSaveable { mutableStateOf(listOf<String>()) }
    var onWhat by rememberSaveable { mutableStateOf(listOf<String>()) }      // trackers, inverters, strings, panels
    var targets by rememberSaveable { mutableStateOf(mapOf<String, String>()) }
    var firstTracker by rememberSaveable { mutableStateOf("") }
    var lastTracker by rememberSaveable { mutableStateOf("") }
    var picking by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }
    val today = plantToday()
    var people by remember { mutableStateOf(emptyList<Person>()) }
    var assignee by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { (api.people() as? ApiResult.Ok)?.let { got -> people = got.value.users.filter { !it.disabled } } }

    fun save() {
        val f = parseTime(from)
        val t = parseTime(to)
        val t1 = firstTracker.trim().toIntOrNull()
        val t2 = lastTracker.trim().toIntOrNull() ?: t1
        val tracked = plant == "plant1" && "trackers" in onWhat
        val trackers = if (t1 != null && t2 != null && tracked) t1..t2 else null
        val on = targets.filter { it.key in onWhat && it.value.isNotBlank() }.mapValues { it.value.trim() }
        error = when {
            title.isBlank() && kinds.isEmpty() -> "Pick the kind of work or write a title"
            (from.isNotBlank() && f == null) || (to.isNotBlank() && t == null) -> "Write times as 05:30 (24 hours)"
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
            val result = api.addAction(title.trim(), detail.trim(), plant, start, end, first?.id, trackers, kinds, on, assignee, tasks.map { it.id }, priority)
            if (result is ApiResult.Ok) {
                val minutes = serverTime(start)?.let { Duration.between(plantNow(), it).toMinutes() } ?: 0
                if (minutes > 0) for ((p, list) in about.groupBy { it.plant }) {
                    api.markAlerts(p, list.map { it.id }, "later", ((minutes + 59) / 60).toInt().coerceAtMost(168))
                }
                onSaved(result.value.actions)
            } else {
                error = NOT_SAVED
            }
            saving = false
        }
    }

    if (picking) {
        val state = rememberDatePickerState()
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
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (about.isEmpty()) "Plan work" else "Add to actions") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (k in KINDS) FilterChip(selected = k in kinds, onClick = { kinds = if (k in kinds) kinds - k else kinds + k }, label = { Text(k) })
                }
                OutlinedTextField(title, { title = it.take(120) }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text(if (kinds.isEmpty()) "Title" else "Title (optional)") })
                OutlinedTextField(
                    detail, { detail = it.take(1000) }, Modifier.fillMaxWidth(), label = { Text("Details") }, minLines = 2,
                )
                if (tasks.isNotEmpty()) Text("Contract tasks: " + tasks.joinToString(", ") { it.id.removePrefix("TSK-") },
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (about.isNotEmpty()) {
                    Text("Contract priority", style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for ((value, label) in PRIORITIES) FilterChip(selected = priority == value,
                            onClick = { priority = if (priority == value) null else value }, label = { Text(label) })
                    }
                }
                if (about.isEmpty() && tasks.isEmpty() && plants.size > 1) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (p in plants) FilterChip(selected = plant == p, onClick = { plant = p }, label = { Text(plantName(p)) })
                }
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val days = listOf(null to "No date", today.toString() to "Today", today.plusDays(1).toString() to "Tomorrow")
                    for ((value, label) in days) FilterChip(selected = day == value, onClick = { day = value }, label = { Text(label) })
                    val other = day?.takeIf { d -> days.none { it.first == d } }
                    FilterChip(selected = other != null, onClick = { picking = true }, label = {
                        Text(other?.let { LocalDate.parse(it).format(DateTimeFormatter.ofPattern("d MMM", Locale.US)) } ?: "Other day")
                    })
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val numbers = KeyboardOptions(keyboardType = KeyboardType.Number)
                    OutlinedTextField(from, { from = it.take(5) }, Modifier.weight(1f), label = { Text("From") },
                        placeholder = { Text("05:30") }, singleLine = true, keyboardOptions = numbers)
                    OutlinedTextField(to, { to = it.take(5) }, Modifier.weight(1f), label = { Text("To") },
                        placeholder = { Text("12:00") }, singleLine = true, keyboardOptions = numbers)
                }
                Text("On", style = MaterialTheme.typography.labelLarge)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val choices = (if (plant == "plant1") listOf("trackers" to "Trackers") else emptyList()) + TARGETS
                    for ((key, label) in choices) {
                        FilterChip(selected = key in onWhat, onClick = { onWhat = if (key in onWhat) onWhat - key else onWhat + key }, label = { Text(label) })
                    }
                }
                if (plant == "plant1" && "trackers" in onWhat) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val numbers = KeyboardOptions(keyboardType = KeyboardType.Number)
                        OutlinedTextField(firstTracker, { firstTracker = it.take(4) }, Modifier.weight(1f), label = { Text("Tracker from") },
                            singleLine = true, keyboardOptions = numbers)
                        OutlinedTextField(lastTracker, { lastTracker = it.take(4) }, Modifier.weight(1f), label = { Text("to") },
                            singleLine = true, keyboardOptions = numbers)
                    }
                    Text("During the work these trackers are not reported as stopped.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                for ((key, label) in TARGETS) if (key in onWhat) {
                    OutlinedTextField(targets[key].orEmpty(), { targets = targets + (key to it.take(200)) }, Modifier.fillMaxWidth(),
                        label = { Text(label) }, placeholder = { Text(TARGET_HINTS.getValue(key)) }, singleLine = true)
                }
                if (people.isNotEmpty()) {
                    Text("Assign to", style = MaterialTheme.typography.labelLarge)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (p in people) FilterChip(selected = assignee == p.username,
                            onClick = { assignee = if (assignee == p.username) null else p.username }, label = { Text(p.name) })
                    }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = { TextButton(onClick = ::save, enabled = !saving) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
