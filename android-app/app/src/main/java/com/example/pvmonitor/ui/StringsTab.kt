package com.example.pvmonitor.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.example.pvmonitor.data.Api
import com.example.pvmonitor.data.InverterStrings
import com.example.pvmonitor.data.HeatmapResponse
import com.example.pvmonitor.data.Plant
import com.example.pvmonitor.data.PlantStrings
import com.example.pvmonitor.data.StringInput
import com.example.pvmonitor.logic.StringClass
import com.example.pvmonitor.logic.median
import com.example.pvmonitor.logic.stringClass
import java.time.LocalDate
import java.util.Locale
import kotlin.math.roundToInt

private fun percent(fraction: Double) = "${(fraction * 100).roundToInt()} %"

private fun amps(v: Double?) = v?.let { String.format(Locale.US, "%.1f A", it) } ?: "—"

@Composable
internal fun StringsTab(
    api: Api,
    today: LocalDate,
    heatmap: Loaded<HeatmapResponse>,
    refreshHeatmap: () -> Unit,
    plant: Plant?,
    plantsFailed: Boolean,
    reloads: Int,
) {
    val ids = heatmap.value?.inverters?.map { it.id }.orEmpty()
    var chosen by rememberSaveable { mutableStateOf<String?>(null) } // null = all inverters
    val inverter = chosen
    val plantId = heatmap.value?.plant
    val (all, refreshAll) = rememberPolled(plantId?.let { "strings:$it:$today" }, intervalMs = 5 * 60_000L) {
        api.strings(plantId!!, today.toString())
    }
    val overview = remember(all.value, ids) { all.value?.let { Overview(it, ids) } }
    // One inverter is a slice of the same answer: whatever source filled it (VCOM or the Logger4000) fills both views.
    val strings = Loaded(
        all.value?.takeIf { inverter != null }?.let { InverterStrings(it.byInverter[inverter].orEmpty(), false) }, all.error, all.loading,
    )
    val refreshStrings = refreshAll
    val mppts = all.value?.per == "mppt"
    val thing = if (mppts) "MPPT" else "string"
    val seen = remember { reloads }
    LaunchedEffect(reloads) { if (reloads != seen) { refreshStrings(); refreshAll() } } // a finished extraction
    val data = strings.value
    val wired = remember(data) { data?.inputs.orEmpty().filterNot { it.reserve } }
    val mid = remember(data) { median(wired.mapNotNull { it.current }) }
    val top = remember(data) { wired.mapNotNull { it.current }.maxOrNull() ?: 0.0 }
    val kinds = remember(data) { data?.inputs.orEmpty().map { stringClass(it.status, it.current, mid, it.reserve, data!!.commsLost) } }
    // Dimmed only: the top bar already carries the plant's age chip.
    val dim = if (strings.error != null || all.error != null || plantsFailed || plant?.state == "stale") OLD_ALPHA else 1f
    val error = strings.error ?: all.error ?: heatmap.error
    val refresh = { refreshHeatmap(); refreshStrings(); refreshAll() }

    ScreenList(strings.loading || all.loading || heatmap.loading, refresh, spacing = 8.dp) {
        error?.let { item { ErrorBanner(it, refresh) } }
        if (ids.isEmpty()) {
            item {
                if (heatmap.value == null) NoValueYet(heatmap.error) else Text("The server sent no inverter list.")
            }
            return@ScreenList
        }
        item {
            var open by remember { mutableStateOf(false) }
            Box {
                OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                    Text(inverter?.let { "Inverter $it" } ?: "All inverters")
                    Icon(Icons.Filled.ArrowDropDown, contentDescription = "Choose inverter")
                }
                DropdownMenu(open, onDismissRequest = { open = false }) {
                    DropdownMenuItem(text = { Text("All inverters") }, onClick = { chosen = null; open = false })
                    for (id in ids) DropdownMenuItem(text = { Text(id) }, onClick = { chosen = id; open = false })
                }
            }
        }
        if (inverter == null) {
            if (overview == null) {
                item { NoValueYet(all.error) }
                return@ScreenList
            }
            if (overview.rows.all { it.cells.isEmpty() }) {
                item { EmptyState("No $thing data today") }
                return@ScreenList
            }
            item {
                PlainCard(Modifier.alpha(dim), spacing = 12.dp) {
                    Text(overview.summary, style = MaterialTheme.typography.titleSmall)
                    MatrixLegend()
                    StringMatrix(overview) { chosen = it }
                    Text(
                        (if (mppts) "One square per MPPT, amps per connected string" else "One square per string, in MPPT order") +
                            (all.value?.time?.let { " · read at $it" } ?: "") +
                            (if (all.value?.source == "logger") " from the Logger4000" else "") + ". Tap a row for its inverter.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(overview.problems.size) {
                val (id, s, kind) = overview.problems[it]
                Card(onClick = { chosen = id }, modifier = Modifier.fillMaxWidth().alpha(dim), colors = cardColors()) {
                    Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("$id · MPPT ${s.mppt ?: "—"}${s.letter}", style = MaterialTheme.typography.titleSmall)
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                Icon(Icons.Filled.Warning, contentDescription = null, Modifier.size(16.dp), tint = stringColor(kind))
                                Text(stringNote(s, kind, null).orEmpty(), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                        Text(amps(s.current), style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"))
                    }
                }
            }
            return@ScreenList
        }
        if (data == null) {
            item { NoValueYet(strings.error) }
            return@ScreenList
        }
        if (data.inputs.isEmpty()) {
            item { EmptyState("No $thing data for this inverter today") }
            return@ScreenList
        }
        if (data.commsLost) item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Filled.Warning, contentDescription = null, tint = neutralTint)
                Text("The inverter is not communicating.", style = MaterialTheme.typography.titleSmall)
            }
        }
        item {
            val old = dim < 1f
            // The server compares with the inverter's average; without its verdict we compare with the median.
            val average = wired.firstOrNull { it.status != null }?.inverterAverage
            PlainCard(Modifier.alpha(dim).semantics(mergeDescendants = true) {}, spacing = 4.dp) {
                Text(
                    if (mppts) "Plant median per string" else if (average != null) "Inverter average" else "Median string current",
                    style = MaterialTheme.typography.labelMedium, color = mutedOn(old),
                )
                Measure(amps(if (data.commsLost) null else average ?: mid), MaterialTheme.typography.displaySmall, dimmed = old)
                val bad = kinds.count { it == StringClass.LOW || it == StringClass.ZERO }
                val silent = kinds.count { it == StringClass.NODATA }
                Text(
                    listOfNotNull(
                        "$bad of ${wired.size} ${thing}s need attention".takeIf { bad > 0 },
                        "$silent of ${wired.size} ${thing}s have no data".takeIf { silent > 0 },
                    ).joinToString("\n").ifEmpty { "No $thing warnings" },
                )
            }
        }
        items(data.inputs.size) { StringBar(data.inputs[it], kinds[it], mid, top, Modifier.alpha(dim)) }
    }
}

@Composable
private fun stringColor(kind: StringClass) = when (kind) {
    StringClass.NORMAL -> MaterialTheme.colorScheme.primary
    StringClass.LOW -> WarningAmber
    StringClass.ZERO -> criticalTint
    StringClass.NODATA, StringClass.RESERVE -> neutralTint
}

private fun stringNote(s: StringInput, kind: StringClass, median: Double?) = when (kind) {
    StringClass.LOW -> when {
        s.status != null || median == null -> "Low" + (s.ratio?.let { ": ${percent(it - 1)} vs inverter average" } ?: "")
        else -> "Low: ${percent(s.current!! / median - 1)} vs median"
    }
    StringClass.ZERO -> if (s.current == null) "No data" else "No current"
    StringClass.NODATA -> "No data"
    else -> null
}

private class MatrixRow(val id: String, val cells: List<Pair<Int, StringClass>>)

/** The whole plant from one payload: a row of squares per inverter, and the strings that need somebody. */
private class Overview(data: PlantStrings, ids: List<String>) {
    val rows: List<MatrixRow>
    val problems: List<Triple<String, StringInput, StringClass>>
    val cols: Int
    val summary: String

    init {
        val found = mutableListOf<Triple<String, StringInput, StringClass>>()
        // The plant's own order; an inverter the list does not know still gets its row.
        rows = (ids + (data.byInverter.keys - ids.toSet()).sorted()).map { id ->
            MatrixRow(id, data.byInverter[id].orEmpty().mapIndexed { i, s ->
                val kind = stringClass(s.status, s.current, s.inverterAverage, s.reserve)
                if (kind == StringClass.LOW || kind == StringClass.ZERO) found += Triple(id, s, kind)
                // Inputs A and B of an MPPT sit side by side; a plant measured per MPPT has one square each.
                (s.mppt?.takeIf { s.letter.isNotEmpty() }?.let { (it - 1) * 2 + if (s.letter == "B") 1 else 0 } ?: i) to kind
            })
        }
        problems = found.sortedBy { it.third != StringClass.ZERO } // no current first; stable, so plant order within
        cols = (rows.maxOfOrNull { r -> r.cells.maxOfOrNull { it.first } ?: 0 } ?: 0) + 1
        val kinds = rows.flatMap { r -> r.cells.map { it.second } }
        fun count(k: StringClass) = kinds.count { it == k }
        summary = listOfNotNull(
            "${kinds.count { it != StringClass.RESERVE }} ${if (data.per == "mppt") "MPPTs" else "strings"}",
            count(StringClass.ZERO).takeIf { it > 0 }?.let { "$it no current" },
            count(StringClass.LOW).takeIf { it > 0 }?.let { "$it low" },
            count(StringClass.NODATA).takeIf { it > 0 }?.let { "$it no data" },
        ).joinToString(" · ").let { if (problems.isEmpty() && count(StringClass.NODATA) == 0) "$it · all normal" else it }
    }
}

@Composable
private fun StringMatrix(o: Overview, onPick: (String) -> Unit) {
    val measurer = rememberTextMeasurer()
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.labelSmall.copy(color = colors.onSurface, fontFeatureSettings = "tnum")
    val names = remember(o, style) { o.rows.map { measurer.measure(it.id, style) } }
    val heads = remember(o, style) { (1..(o.cols + 1) / 2).map { measurer.measure("$it", style.copy(color = colors.onSurfaceVariant)) } }
    val tints = StringClass.entries.associateWith { stringColor(it) }
    val line = with(LocalDensity.current) { names.first().size.height.toDp() }
    val rowHeight = maxOf(line, 16.dp)
    Canvas(
        Modifier.fillMaxWidth().height(line + rowHeight * o.rows.size)
            .semantics { contentDescription = "String map. ${o.summary}" }
            .pointerInput(o) {
                detectTapGestures { at -> o.rows.getOrNull(((at.y - line.toPx()) / rowHeight.toPx()).toInt())?.takeIf { at.y >= line.toPx() }?.let { onPick(it.id) } }
            },
    ) {
        val left = names.maxOf { it.size.width } + 8.dp.toPx()
        val gap = 3.dp.toPx() // between MPPTs
        val cell = (size.width - left - gap * ((o.cols - 1) / 2)) / o.cols
        val inset = 1.dp.toPx()
        fun x(col: Int) = left + col * cell + (col / 2) * gap
        heads.forEachIndexed { m, text ->
            if (text.size.width <= cell * 2) drawText(text, topLeft = Offset(x(m * 2) + cell - text.size.width / 2, 0f))
        }
        o.rows.forEachIndexed { r, row ->
            val y = line.toPx() + r * rowHeight.toPx()
            drawText(names[r], topLeft = Offset(0f, y + (rowHeight.toPx() - names[r].size.height) / 2))
            for ((col, kind) in row.cells) {
                val at = Offset(x(col) + inset, y + inset)
                val box = Size(cell - 2 * inset, rowHeight.toPx() - 2 * inset)
                // A reserve input is not wired: an empty outline, not a fault.
                if (kind == StringClass.RESERVE) drawRect(colors.outlineVariant, at, box, style = Stroke(1.dp.toPx()))
                else drawRect(tints.getValue(kind), at, box)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MatrixLegend() {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        for ((kind, label) in listOf(
            StringClass.NORMAL to "Normal", StringClass.LOW to "Low", StringClass.ZERO to "No current",
            StringClass.NODATA to "No data", StringClass.RESERVE to "Reserve",
        )) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            val color = if (kind == StringClass.RESERVE) MaterialTheme.colorScheme.outlineVariant else stringColor(kind)
            Canvas(Modifier.size(10.dp)) {
                if (kind == StringClass.RESERVE) drawRect(color, style = Stroke(1.dp.toPx())) else drawRect(color)
            }
            Text(label, style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun StringBar(s: StringInput, kind: StringClass, median: Double?, top: Double, modifier: Modifier) {
    val color = stringColor(kind)
    val note = stringNote(s, kind, median)
    val current = s.current.takeUnless { kind == StringClass.NODATA }
    val dark = isSystemInDarkTheme()
    val hatch = rememberHatch(dark)
    val track = when (kind) {
        StringClass.NODATA -> Modifier.background(noDataFill(dark)).background(hatch)
        else -> Modifier.background(MaterialTheme.colorScheme.surfaceContainerHighest, MaterialTheme.shapes.extraSmall)
    }
    Column(modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("MPPT ${s.mppt ?: "—"}${s.letter}", Modifier.widthIn(min = 80.dp), style = MaterialTheme.typography.labelLarge)
            Box(Modifier.weight(1f).height(16.dp).then(track)) {
                val fraction = if (current == null || top <= 0 || kind == StringClass.RESERVE) 0f else (current / top).toFloat().coerceIn(0f, 1f)
                if (fraction > 0f) Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(color, MaterialTheme.shapes.extraSmall))
            }
            Text(
                if (kind == StringClass.RESERVE) "Reserve" else amps(current), Modifier.widthIn(min = 56.dp), textAlign = TextAlign.End,
                style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"),
            )
        }
        if (note != null) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Icon(if (kind == StringClass.NODATA) Icons.Filled.Clear else Icons.Filled.Warning, contentDescription = null, Modifier.size(16.dp), tint = color)
            Text(note, style = MaterialTheme.typography.bodySmall)
        }
    }
}
