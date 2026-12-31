package com.example.pvmonitor.ui

import androidx.compose.runtime.getValue
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.unit.dp
import com.example.pvmonitor.data.Api
import com.example.pvmonitor.data.Plant
import com.example.pvmonitor.data.PlantsResponse
import com.example.pvmonitor.logic.Status
import com.example.pvmonitor.logic.ageLabel
import com.example.pvmonitor.logic.clock
import com.example.pvmonitor.logic.energy
import com.example.pvmonitor.logic.kw
import com.example.pvmonitor.logic.measured
import com.example.pvmonitor.logic.plantStatus
import com.example.pvmonitor.logic.sortPlants
import com.example.pvmonitor.logic.specificPower
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun PlantsScreen(api: Api, plants: Loaded<PlantsResponse>, alertsError: String?, onRefresh: () -> Unit, onPlant: (String) -> Unit) {
    val ago = LocalPollEnv.current.cache.secondsSince("plants")
    val scroll = rememberLazyListState()
    val update = Updater.release != null
    // The card arrives after the plants: a list still at the top must show it, not keep the first plant in place.
    if (update) Snapshot.withoutReadObservation {
        if (scroll.firstVisibleItemIndex == 0 && scroll.firstVisibleItemScrollOffset == 0) scroll.requestScrollToItem(0)
    }
    ScreenList(plants.loading, onRefresh, state = scroll) {
        if (update) item(key = "app-update") { UpdateCard(api) } // no plant id has a dash
        pollError(plants.error, alertsError)?.let { item { ErrorBanner(it, onRefresh) } }
        val list = plants.value?.plants
        when {
            list == null -> item { NoValueYet(plants.error) }
            list.isEmpty() -> item { Text("The server reported no plants.") }
            else -> for (p in sortPlants(list)) {
                item(key = p.id) { PlantCard(p, ago, offline = plants.error != null) { onPlant(p.id) } }
            }
        }
    }
}

@Composable
private fun StatusLabel(status: Status) {
    val (icon, tint) = when (status) {
        Status.CRITICAL -> Icons.Filled.Warning to criticalTint
        Status.WARNING, Status.STALE -> Icons.Filled.Info to warningTint
        Status.NIGHT, Status.NO_DATA, Status.OFFLINE -> Icons.Filled.Close to neutralTint
        Status.UNKNOWN -> Icons.Filled.Warning to warningTint
        Status.OK -> Icons.Filled.CheckCircle to okTint
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.padding(end = 4.dp).size(20.dp))
        Text(status.label, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
fun PlantCard(p: Plant, fetchedAgoS: Long, offline: Boolean, onClick: () -> Unit) {
    val old = p.state == "stale" || p.state == "nodata"
    val dim = old || offline
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val power = p.measured(p.powerKw)
    val share = specificPower(power, p.capacityKwp)

    Card(onClick = onClick, modifier = Modifier.fillMaxWidth(), colors = cardColors(), border = glassBorder()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(p.name.ifBlank { plantName(p.id) }, style = MaterialTheme.typography.titleLarge)
                    p.capacityKwp?.let {
                        Text(String.format(Locale.US, "%.1f MWp", it / 1000), style = MaterialTheme.typography.bodySmall, color = muted)
                    }
                }
                StatusLabel(plantStatus(p, offline))
            }
            if (old) Notice(clock(p.dataTime)?.let { "No data since $it" } ?: "No data today")
            Column(
                Modifier.alpha(if (dim) OLD_ALPHA else 1f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(verticalAlignment = Alignment.Bottom) {
                    Measure(kw(power), MaterialTheme.typography.displaySmall, Modifier.weight(1f), dimmed = dim)
                    share?.let { Text("${(it * 100).roundToInt()} %", Modifier.padding(bottom = 4.dp), color = mutedOn(dim)) }
                }
                // No bar at all without a value: an empty bar reads as zero.
                share?.let { 
                    val shown by animateFloatAsState(it, tween(Motion.DRAW), label = "share")
                    LinearProgressIndicator(
                        progress = { shown }, modifier = Modifier.fillMaxWidth().height(8.dp),
                        trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        gapSize = 0.dp, drawStopIndicator = {}, // Material's end dot reads as a second value
                    )
                 }
                Row {
                    val small = MaterialTheme.typography.titleMedium
                    Kpi("Today", energy(p.measured(p.energyTodayKwh)), Modifier.weight(1f), small, dim)
                    Kpi("POA", p.measured(p.poaWm2)?.let { "${it.roundToInt()} W/m²" } ?: "—", Modifier.weight(1f), small, dim)
                    Kpi("Inverters", "${p.invertersOnline.takeUnless { old && it == 0 } ?: "—"}/${p.invertersTotal ?: "—"}", Modifier.weight(0.8f), small, dim)
                }
                AlertCountsRow(p.alerts?.red, p.alerts?.yellow)
            }
            if (p.source == "logger") {
                LoggerChip(loggerNotice(p.loggerSince))
            }
            if (p.skyVariable) NoteChip(CLOUDS_NOTICE)
            // Old data already says since when, above.
            if (!old) Text(
                p.ageS?.let { "Updated ${ageLabel(it + fetchedAgoS)}" } ?: "Update time unknown",
                style = MaterialTheme.typography.bodySmall,
                color = muted,
            )
        }
    }
}

@Composable
fun AlertCountsRow(red: Int?, yellow: Int?, grey: Int? = null, hideZeros: Boolean = false) {
    if (red == null || yellow == null) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.Warning, contentDescription = null, Modifier.size(20.dp), tint = warningTint)
            Text(" Alerts unavailable")
        }
        return
    }
    Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
        for ((severity, n) in listOfNotNull("red" to red, "yellow" to yellow, grey?.let { "grey" to it })) {
            if (hideZeros && n == 0) continue // when not everything is known, "0" would read as all clear
            Row(verticalAlignment = Alignment.CenterVertically) {
                // A full-colour alarm icon beside "0" would read as an alarm.
                Box(Modifier.alpha(if (n == 0) 0.3f else 1f)) { SeverityIcon(severity) }
                Text(" $n ${severityLabel(severity).lowercase()}")
            }
        }
    }
}
