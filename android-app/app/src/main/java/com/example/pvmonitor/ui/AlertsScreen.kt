package com.example.pvmonitor.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.example.pvmonitor.data.Alert
import com.example.pvmonitor.data.AlertsResponse
import com.example.pvmonitor.data.Api
import com.example.pvmonitor.data.Plant
import com.example.pvmonitor.logic.groupAlerts
import com.example.pvmonitor.logic.identity
import com.example.pvmonitor.logic.infoGroups
import com.example.pvmonitor.logic.level
import com.example.pvmonitor.logic.open
import com.example.pvmonitor.logic.sortAlerts

/** [plant] is already applied by the caller's request; [origin] is filtered here. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AlertsScreen(
    api: Api,
    alerts: Loaded<AlertsResponse>,
    plants: List<Plant>,
    onRefresh: () -> Unit,
    plant: String?,
    origin: String?,
    onPlant: (String) -> Unit,
) {
    val shownPlants = plants.filter { plant == null || it.id == plant }
    var history by rememberSaveable { mutableStateOf(false) }
    val (mark, failed) = rememberMarker(api, onRefresh)
    var planFor by remember { mutableStateOf<List<Alert>?>(null) }
    var added by remember { mutableStateOf(false) }
    planFor?.let { about ->
        PlanDialog(api, plants.map { it.id }, about, onDismiss = { planFor = null }) {
            planFor = null
            added = true
            // Kept as work to do: it no longer waits to be read. Alerts that need someone stay until dealt with.
            if (about.all { it.level == "grey" }) mark(about, "read", null) else onRefresh()
        }
    }
    ScreenList(alerts.loading, onRefresh) {
        item {
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                listOf("Active", "History").forEachIndexed { i, label ->
                    SegmentedButton(
                        selected = history == (i == 1),
                        onClick = { history = i == 1 },
                        shape = SegmentedButtonDefaults.itemShape(i, 2),
                    ) { Text(label) }
                }
            }
        }
        if (plant != null || origin != null) {
            item {
                Text("Showing only: " + listOfNotNull(plant?.let(::plantName), origin?.replace('_', ' ')).joinToString(" · "))
            }
        }
        pollError(null, alerts.error)?.let { item { ErrorBanner(it, onRefresh) } }
        val response = alerts.value
        if (response == null) {
            item { NoValueYet(alerts.error) }
            return@ScreenList
        }
        val list = sortAlerts(
            (if (history) response.history else response.active).filter { origin == null || it.origin == origin },
        )
        // The server could not evaluate these plants: their absence from the list says nothing.
        val (unknown, known) = shownPlants.partition { !history && it.alerts == null }
        for (p in unknown) item { Notice("Alerts unavailable for ${p.name.ifBlank { plantName(p.id) }}") }
        if (list.isEmpty() && (unknown.isEmpty() || known.isNotEmpty())) {
            item {
                EmptyState(
                    (if (history) "No alerts in history" else "No active alerts") +
                        (if (unknown.isEmpty()) "" else " for ${known.joinToString { it.name.ifBlank { plantName(it.id) } }}") +
                        if (alerts.error != null) " at the last successful check" else "",
                    good = !history && alerts.error == null,
                )
            }
        }
        failed?.let { item { Notice(it) } }
        if (added && !history) item(key = "added") { Text("Added to Actions", color = MaterialTheme.colorScheme.primary) }
        if (history) {
            for (g in groupAlerts(list)) item(key = identity(g.first())) { AlertRow(g, "Open plant") { onPlant(g.first().plant) } }
            return@ScreenList
        }
        // What needs someone first, as on the Actions page; then what is only to read, one row per kind.
        val (read, act) = list.filter { it.open }.partition { it.level == "grey" }
        for (g in groupAlerts(act)) item(key = identity(g.first())) {
            AlertRow(g, "Open plant", actions = { if (Account.me.can("plan")) TextButton(onClick = { planFor = g }) { Text("Plan") } }) { onPlant(g.first().plant) }
        }
        if (read.isNotEmpty()) item(key = "read") { Text("To read", style = MaterialTheme.typography.titleMedium) }
        for (g in infoGroups(read)) item(key = identity(g.first()) + "read") {
            AlertRow(g, "Open plant", actions = {
                Row {
                    if (Account.me.can("alerts")) TextButton(onClick = { mark(g, "read", null) }) { Text("Mark as read") }
                    if (Account.me.can("plan")) TextButton(onClick = { planFor = g }) { Text("Add to actions") }
                }
            }) {
                onPlant(g.first().plant)
            }
        }
        val dealt = list.count { !it.open }
        if (dealt > 0) item(key = "dealt") {
            Text("$dealt dealt with or read", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
