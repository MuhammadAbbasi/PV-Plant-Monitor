package com.example.pvmonitor.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import com.example.pvmonitor.data.Alert
import com.example.pvmonitor.data.AlertsResponse
import com.example.pvmonitor.data.Api
import com.example.pvmonitor.data.ApiResult
import com.example.pvmonitor.logic.clock
import com.example.pvmonitor.logic.groupAlerts
import com.example.pvmonitor.logic.identity
import com.example.pvmonitor.logic.open
import com.example.pvmonitor.logic.sortAlerts
import kotlinx.coroutines.launch

/** Marks alerts for every phone, then reloads; [failed] holds the reason when the server did not take it. */
@Composable
fun rememberMarker(api: Api, onDone: () -> Unit): Pair<(List<Alert>, String, Int?) -> Unit, String?> {
    val scope = rememberCoroutineScope()
    var failed by remember { mutableStateOf<String?>(null) }
    val mark: (List<Alert>, String, Int?) -> Unit = { alerts, action, hours ->
        scope.launch {
            val results = alerts.groupBy { it.plant }.map { (plant, list) -> api.markAlerts(plant, list.map { it.id }, action, hours) }
            failed = if (results.all { it is ApiResult.Ok }) null else "Not saved. Check the connection and try again."
            onDone()
        }
    }
    return mark to failed
}

/** What needs someone: at once, then in time, then what was already dealt with. Closed by the plant when the fault goes. */
@Composable
fun ActionsScreen(alerts: Loaded<AlertsResponse>, api: Api, onRefresh: () -> Unit, onPlant: (String) -> Unit) {
    val (mark, failed) = rememberMarker(api, onRefresh)
    var showHandled by rememberSaveable { mutableStateOf(false) }
    ScreenList(alerts.loading, onRefresh) {
        pollError(null, alerts.error)?.let { item { ErrorBanner(it, onRefresh) } }
        failed?.let { item { Notice(it) } }
        val active = alerts.value?.active
        if (active == null) {
            item { NoValueYet(alerts.error) }
            return@ScreenList
        }
        val todo = sortAlerts(active.filter { it.cls == "now" || it.cls == "plan" })
        val (open, handled) = todo.partition { it.open }
        if (open.isEmpty()) item { EmptyState("Nothing needs action", good = alerts.error == null) }
        for ((cls, title) in listOf("now" to "Act now", "plan" to "Plan")) {
            val groups = groupAlerts(open.filter { it.cls == cls })
            if (groups.isEmpty()) continue
            item(key = cls) { Text("$title · ${groups.size}", style = MaterialTheme.typography.titleMedium) }
            for (g in groups) item(key = identity(g.first())) {
                AlertRow(g, "Open plant", actions = { MarkButtons(g, mark) }) { onPlant(g.first().plant) }
            }
        }
        if (handled.isNotEmpty()) {
            item(key = "handled") {
                TextButton(onClick = { showHandled = !showHandled }) {
                    Text((if (showHandled) "Hide" else "Show") + " dealt with · ${handled.size}")
                }
            }
            if (showHandled) for (g in groupAlerts(handled)) item(key = identity(g.first()) + "handled") {
                AlertRow(g, "Open plant", actions = {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val h = g.first().handled
                        TextButton(onClick = { mark(g, "reopen", null) }) { Text("Reopen") }
                        Text(
                            if (h?.action == "later") "Postponed until ${clock(h.until) ?: "later"}" else "Done ${clock(h?.at).orEmpty()}",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }) { onPlant(g.first().plant) }
            }
        }
    }
}

@Composable
private fun MarkButtons(group: List<Alert>, mark: (List<Alert>, String, Int?) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = { mark(group, "done", null) }) { Text("Done") }
        Box {
            TextButton(onClick = { menu = true }) { Text("Later") }
            DropdownMenu(menu, onDismissRequest = { menu = false }) {
                for ((label, hours) in listOf("In 1 hour" to 1, "In 4 hours" to 4, "Tomorrow" to 24, "In 3 days" to 72)) {
                    DropdownMenuItem(text = { Text(label) }, onClick = { menu = false; mark(group, "later", hours) })
                }
            }
        }
    }
}
