package com.example.pvmonitor.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.example.pvmonitor.data.Api
import com.example.pvmonitor.data.InverterMetric
import com.example.pvmonitor.data.InvertersResponse
import com.example.pvmonitor.logic.latestValue
import java.time.LocalDate
import java.util.Locale

/** Is this reading on the wrong side of the metric's line (insulation under its alarm, a limit that is not the set one)? */
internal fun breaches(metric: InverterMetric, v: Double): Boolean {
    val ref = metric.reference ?: return false
    return when (metric.worst) { "low" -> v < ref; "high" -> v > ref; else -> v != ref }
}

/** The value of each inverter for each metric: at [slot], or the newest of the day when no time is picked. */
internal fun valuesAt(data: InvertersResponse, slot: Int?): Map<String, List<Double?>> =
    data.inverters.associate { inv ->
        inv.id to data.metrics.map { m ->
            val row = m.values[inv.id].orEmpty()
            if (slot == null) latestValue(row)?.second else row.getOrNull(slot)
        }
    }

private fun cell(v: Double?) = when {
    v == null -> "—"
    v >= 1000 -> String.format(Locale.US, "%.0fk", v / 1000) // 20000 kΩ is "20k": the column stays narrow
    v >= 100 -> String.format(Locale.US, "%.0f", v)
    else -> String.format(Locale.US, "%.1f", v)
}

/** Every inverter on one graph, one quantity at a time, and each inverter's values under it. */
@Composable
internal fun InvertersTab(
    api: Api, plantId: String, date: LocalDate, today: LocalDate, onPrevious: () -> Unit, onNext: () -> Unit,
) {
    val (polled, refresh) = rememberPolled("inverters:$plantId:$date") { api.inverters(plantId, date.toString()) }
    val data = held(polled)
    var key by rememberSaveable { mutableStateOf("power") }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var slot by remember(plantId, date) { mutableStateOf<Int?>(null) }
    val dim = polled.value == null || polled.error != null || (date == today && polled.value.state == "stale")

    ScreenList(polled.loading, refresh, spacing = 8.dp) {
        polled.error?.let { item { ErrorBanner(it, refresh) } }
        item { DateArrows(date, today, onPrevious, onNext) }
        if (data == null) {
            item { NoValueYet(polled.error) }
            return@ScreenList
        }
        val metric = data.metrics.firstOrNull { it.key == key } ?: data.metrics.firstOrNull()
        if (metric == null) {
            item { EmptyState("No inverter data for this day") }
            return@ScreenList
        }
        item {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                for (m in data.metrics) FilterChip(selected = m.key == metric.key, onClick = { key = m.key }, label = { Text(m.name) })
            }
        }
        item {
            PlainCard(Modifier.alpha(if (dim) OLD_ALPHA else 1f)) {
                val lines = remember(data, metric.key) {
                    InverterLines(data.inverters.map { it.id }, data.inverters.map { metric.values[it.id].orEmpty() }, data.time.size, metric.worst)
                }
                LinesChart(
                    "${data.plant}:${data.date}:${metric.key}", data.time, lines, metric.unit, slot, { slot = it },
                    log = metric.log, reference = metric.reference,
                    referenceLabel = metric.reference?.let { (if (metric.key == "iso") "Alarm " else "Set ") + valueText(it, metric.unit) }.orEmpty(),
                    selected = selected, what = metric.name,
                )
            }
        }
        val at = slot?.coerceIn(0, (data.time.size - 1).coerceAtLeast(0))
        val values = valuesAt(data, at)
        item {
            Column(Modifier.padding(top = 8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        at?.let { "Values at ${data.time.getOrNull(it)}" } ?: "Latest values",
                        Modifier.weight(1f), style = MaterialTheme.typography.titleSmall,
                    )
                    if (at != null) Text(
                        "Show latest", Modifier.clip(MaterialTheme.shapes.small).clickable(role = Role.Button) { slot = null }.padding(8.dp),
                        style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
                    )
                }
                TableRow("Inverter", data.metrics.map { it.unit }, metric, data.metrics, header = true)
            }
        }
        items(data.inverters.size, key = { data.inverters[it].id }) { i ->
            val id = data.inverters[i].id
            TableRow(
                id, values[id].orEmpty().map(::cell), metric, data.metrics, raw = values[id].orEmpty(),
                note = data.status[id]?.takeIf { at == null && date == today && it != "On-grid Operation" },
                picked = id == selected, onClick = { selected = id.takeIf { it != selected } },
            )
        }
    }
}

/** A row of the values table. The shown metric's column is the strong one; a value past its alarm line is red. */
@Composable
private fun TableRow(
    id: String, cells: List<String>, shown: InverterMetric, metrics: List<InverterMetric>, header: Boolean = false,
    raw: List<Double?> = emptyList(), note: String? = null, picked: Boolean = false, onClick: (() -> Unit)? = null,
) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val style = (if (header) MaterialTheme.typography.labelMedium else MaterialTheme.typography.bodyMedium).copy(fontFeatureSettings = "tnum")
    Row(
        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.small)
            .background(if (picked) MaterialTheme.colorScheme.secondaryContainer else androidx.compose.ui.graphics.Color.Transparent)
            .then(if (onClick != null) Modifier.clickable(onClickLabel = "Show $id on the graph", onClick = onClick) else Modifier)
            .padding(horizontal = 8.dp, vertical = if (header) 4.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1.4f)) {
            Text(id, style = style, color = if (header) muted else MaterialTheme.colorScheme.onSurface, fontWeight = if (header) null else FontWeight.Medium)
            note?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = muted, maxLines = 1) }
        }
        cells.forEachIndexed { c, text ->
            val m = metrics[c]
            val bad = !header && raw.getOrNull(c)?.let { breaches(m, it) } == true
            Text(
                text, Modifier.weight(1f), style = style, textAlign = TextAlign.End, maxLines = 1,
                color = when {
                    bad -> criticalTint
                    header || m.key != shown.key -> muted
                    else -> MaterialTheme.colorScheme.onSurface
                },
                fontWeight = if (m.key == shown.key) FontWeight.SemiBold else null,
            )
        }
    }
}
