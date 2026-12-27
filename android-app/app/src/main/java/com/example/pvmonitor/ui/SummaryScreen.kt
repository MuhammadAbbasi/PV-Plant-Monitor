package com.example.pvmonitor.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.example.pvmonitor.data.AlertsResponse
import com.example.pvmonitor.data.Api
import com.example.pvmonitor.data.ChartResponse
import com.example.pvmonitor.data.Plant
import com.example.pvmonitor.data.PlantsResponse
import com.example.pvmonitor.logic.clock
import com.example.pvmonitor.logic.energy
import com.example.pvmonitor.logic.groupAlerts
import com.example.pvmonitor.logic.identity
import com.example.pvmonitor.logic.kw
import com.example.pvmonitor.logic.openAlerts
import com.example.pvmonitor.logic.plantToday
import com.example.pvmonitor.logic.total

private val SecondPlant = Color(0xFF00897B) // not orange: orange means Logger4000

@Composable
fun SummaryScreen(
    api: Api,
    plants: Loaded<PlantsResponse>,
    alerts: Loaded<AlertsResponse>,
    onRefresh: () -> Unit,
    onPlant: (String) -> Unit,
) {
    val date = plantToday().toString()
    val (plant1, refreshPlant1) = rememberPolled("chart:plant1:$date") { api.chart("plant1", date) }
    val (plant2, refreshPlant2) = rememberPolled("chart:plant2:$date") { api.chart("plant2", date) }
    val refresh = { onRefresh(); refreshPlant1(); refreshPlant2() }
    val error = pollError(plants.error, alerts.error) 
        ?: plant1.error?.let { "Plant 1's curve is not updating. $it" }
        ?: plant2.error?.let { "Plant 2's curve is not updating. $it" }
    val latest = remember(alerts.value) {
        alerts.value?.run { groupAlerts((active + history).sortedByDescending { it.tripTime.orEmpty() }).take(10) }
    }

    ScreenList(plants.loading || alerts.loading, refresh) {
        error?.let { item { ErrorBanner(it, refresh) } }
        val list = plants.value?.plants
        if (list == null) {
            item { NoValueYet(plants.error) }
        } else {
            item { Totals(list, alerts, plants.error != null) }
        }
        item { PowerToday(plant1, plant2) }
        item { Text("Latest alerts", style = MaterialTheme.typography.titleMedium) }
        if (latest == null) {
            item { NoValueYet(alerts.error) }
        } else {
            if (latest.isEmpty()) {
                item { Text(if (alerts.error == null) "No recent alerts" else "No recent alerts at the last successful check") }
            }
            for (g in latest) item(key = identity(g.first())) { AlertRow(g) { onPlant(g.first().plant) } }
        }
    }
}

@Composable
private fun Totals(plants: List<Plant>, alerts: Loaded<AlertsResponse>, offline: Boolean) {
    val power = total(plants) { it.powerKw }
    val energyToday = total(plants) { it.energyTodayKwh }
    val online = total(plants) { p -> p.invertersOnline?.takeIf { p.invertersTotal != null }?.toDouble() }
    val capacity = power.included.mapNotNull { it.capacityKwp }.sum()
    val stale = plants.filter { it.state == "stale" }
    val dimmed = offline || stale.isNotEmpty()
    val muted = MaterialTheme.colorScheme.onSurfaceVariant

    PlainCard {
        Column(Modifier.alpha(if (dimmed) OLD_ALPHA else 1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Kpi("Power now", kw(power.value), style = MaterialTheme.typography.displaySmall, dimmed = dimmed)
            if (capacity > 0) Text("of ${kw(capacity)} capacity", color = mutedOn(dimmed))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Kpi("Energy today", energy(energyToday.value), Modifier.weight(1f), dimmed = dimmed)
                Kpi(
                    "Inverters online",
                    online.value?.let { "${it.toInt()}/${online.included.sumOf { p -> p.invertersTotal!! }}" } ?: "—",
                    Modifier.weight(1f), dimmed = dimmed,
                )
            }
        }
        // One line per set of missing plants, naming the totals they are not in.
        listOf("power" to power, "energy" to energyToday, "inverters" to online)
            .filter { it.second.missing.isNotEmpty() }
            .groupBy({ it.second.missing.joinToString() }, { it.first })
            .forEach { (names, totals) -> Text("Not included in ${totals.joinToString()}: $names (no data)") }
        // Old plants that share a time share a line.
        stale.groupBy { clock(it.dataTime) ?: "—" }
            .forEach { (since, old) -> Notice("No data since $since: ${old.joinToString { it.name }}") }

        HorizontalDivider()
        Text("Open alerts", style = MaterialTheme.typography.labelMedium, color = muted)
        val open = openAlerts(plants, alerts.value?.active, alerts.error != null)
        val unknown = plants.filter { it.alerts == null }.map { it.name.ifBlank { it.id } }
        AlertCountsRow(open.counts?.red, open.counts?.yellow, open.counts?.grey, hideZeros = open.partial || offline)
        if (unknown.isNotEmpty() && open.counts != null) {
            Text("Alerts unknown for: ${unknown.joinToString()}", fontWeight = FontWeight.SemiBold)
        }
        if (alerts.error != null && open.counts != null) {
            Text(if (open.fromPlants) "Counts from the plant summary" else "Counts from the last successful check", color = muted)
        }
    }
}

@Composable
private fun PowerToday(plant1: Loaded<ChartResponse>, plant2: Loaded<ChartResponse>) {
    val a = plant1.value?.powerKw.orEmpty()
    val b = plant2.value?.powerKw.orEmpty()
    val slots = 288
    val total = remember(plant1.value, plant2.value) {
        List(slots) { i ->
            val x = a.getOrNull(i)
            val y = b.getOrNull(i)
            if (x == null && y == null) null else (x ?: 0.0) + (y ?: 0.0)
        }
    }
    val peak = remember(total) { total.filterNotNull().maxOrNull() }
    val sun = plant1.value ?: plant2.value
    val window = remember(total) { chartWindow(sun?.sunrise, sun?.sunset, slots, total) } // daylight, as in the plant's own graph
    val capacity = (plant1.value?.capacityKwp ?: 0.0) + (plant2.value?.capacityKwp ?: 0.0)
    val top = maxOf(capacity, peak ?: 0.0)
    val grid = MaterialTheme.colorScheme.outlineVariant
    val blue = SourceBlue
    val charts = listOf("Plant 1" to plant1, "Plant 2" to plant2)
    val failed = charts.filter { it.second.error != null }

    val measurer = rememberTextMeasurer()
    val axis = MaterialTheme.typography.labelSmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant, fontFeatureSettings = "tnum")
    PlainCard {
        Text("Power today", style = MaterialTheme.typography.titleMedium)
        if (peak == null || top <= 0) {
            when {
                failed.isNotEmpty() -> Text("Couldn't load today's curve (${failed.joinToString { it.first }}).")
                charts.any { it.second.value == null } -> Skeleton(Modifier.fillMaxWidth().height(236.dp))
                else -> Text("No data for this day", Modifier.padding(vertical = 24.dp))
            }
            return@PlainCard
        }
        val absent = charts.filter { it.second.value == null }
        if (absent.isNotEmpty() || failed.isNotEmpty()) {
            Text(
                if (absent.isNotEmpty()) "Partial curve: ${absent.joinToString { it.first }} is not loaded."
                else "Not updating: ${failed.joinToString { it.first }}.",
                fontWeight = FontWeight.SemiBold,
            )
        }
        Text("Scale 0 – ${kw(top)} · peak ${kw(peak)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        val dim = if (failed.isNotEmpty() || charts.any { it.second.value?.state == "stale" }) OLD_ALPHA else 1f
        Canvas(
            Modifier.fillMaxWidth().height(180.dp).alpha(dim).semantics {
                contentDescription = "Stacked power of both plants today, peak ${kw(peak)}"
            },
        ) {
            val dx = size.width / window.count()
            fun x(slot: Int) = (slot - window.first) * dx
            val labels = window.filter { it % 24 == 0 }.map { it to measurer.measure("%02d:00".format(it / 12), axis) }
            val bottom = size.height - 4.dp.toPx() - measurer.measure("0", axis).size.height
            fun y(v: Double) = bottom * (1 - (v / top).toFloat().coerceIn(0f, 1f))
            for (q in 0..4) {
                val gy = bottom * q / 4
                drawLine(grid, Offset(0f, gy), Offset(size.width, gy))
            }
            var free = 0f // large fonts: skip a label that would touch the one before
            for ((slot, text) in labels) {
                val left = (x(slot) - text.size.width / 2f).coerceIn(0f, size.width - text.size.width)
                if (left < free) continue
                drawText(text, topLeft = Offset(left, size.height - text.size.height))
                free = left + text.size.width + 8.dp.toPx()
            }
            // One area per unbroken run, so missing slots stay empty instead of dropping to zero.
            fun area(values: List<Double?>, base: List<Double?>, color: Color) {
                var i = window.first
                while (i <= window.last) {
                    if (values.getOrNull(i) == null) { i++; continue }
                    var end = i
                    while (end <= window.last && values.getOrNull(end) != null) end++
                    val path = Path()
                    path.moveTo(x(i), y(base.getOrNull(i) ?: 0.0))
                    for (k in i until end) {
                        val v = values[k]!! + (base.getOrNull(k) ?: 0.0)
                        path.lineTo(x(k), y(v))
                        path.lineTo(x(k + 1), y(v))
                    }
                    for (k in end - 1 downTo i) {
                        val v = base.getOrNull(k) ?: 0.0
                        path.lineTo(x(k + 1), y(v))
                        path.lineTo(x(k), y(v))
                    }
                    path.close()
                    drawPath(path, color)
                    i = end
                }
            }
            area(a, emptyList(), blue)
            area(b, a, SecondPlant)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Legend(blue, "Plant 1" + if (a.all { it == null }) " (no data)" else "")
            Legend(SecondPlant, "Plant 2" + if (b.all { it == null }) " (no data)" else "")
        }
        Text("Gaps mean no data.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Coloured square, text in the normal colour so it stays readable. */
@Composable
private fun Legend(color: Color, text: String) {
    Row {
        Text("■ ", color = color)
        Text(text)
    }
}
