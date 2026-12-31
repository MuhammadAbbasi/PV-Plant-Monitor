package com.example.pvmonitor.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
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
import androidx.compose.ui.graphics.lerp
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
import com.example.pvmonitor.data.StringHistory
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
                PlainCard(Modifier.alpha(dim), spacing = 16.dp) {
                    Text(overview.summary, style = MaterialTheme.typography.titleSmall)
                    MatrixLegend()
                    StringMatrix(overview) { chosen = it }
                    StringDots(overview) { chosen = it }
                    Text(
                        (when {
                            overview.rows.none { r -> r.amps.any { it.first > 0 } } -> if (mppts) "One square per MPPT" else "One square per string, in MPPT order"
                            mppts -> "One square and one dot per MPPT, amps per connected string"
                            else -> "One square and one dot per string. A dot far below the rest of its inverter is a weak string"
                        }) +
                            (all.value?.time?.let { " · read at $it" } ?: "") +
                            (if (all.value?.source == "logger") " from the Logger4000" else "") + ". Tap an inverter to open it.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(overview.problems.size) {
                val (id, s, kind) = overview.problems[it]
                Card(onClick = { chosen = id }, modifier = Modifier.fillMaxWidth().alpha(dim), colors = cardColors(), border = glassBorder()) {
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
        if (!mppts && plantId != null) item(key = "history") { StringHistoryCard(api, plantId, inverter, today) }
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

private class MatrixRow(val id: String, val cells: List<Pair<Int, StringClass>>, val amps: List<Pair<Double, StringClass>>)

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
            val inputs = data.byInverter[id].orEmpty()
            val amps = inputs.filterNot { it.reserve }.mapNotNull { s -> s.current?.let { it to stringClass(s.status, s.current, s.inverterAverage, s.reserve) } }
            MatrixRow(id, inputs.mapIndexed { i, s ->
                val kind = stringClass(s.status, s.current, s.inverterAverage, s.reserve)
                if (kind == StringClass.LOW || kind == StringClass.ZERO) found += Triple(id, s, kind)
                // Inputs A and B of an MPPT sit side by side; a plant measured per MPPT has one square each.
                (s.mppt?.takeIf { s.letter.isNotEmpty() }?.let { (it - 1) * 2 + if (s.letter == "B") 1 else 0 } ?: i) to kind
            }, amps)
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
    FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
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

/** Every string's current as a dot above its inverter: the plant's spread at a glance, weak strings hanging below. */
@Composable
private fun StringDots(o: Overview, onPick: (String) -> Unit) {
    val top = o.rows.maxOfOrNull { r -> r.amps.maxOfOrNull { it.first } ?: 0.0 } ?: 0.0
    if (top <= 0.0) return   // night, or nothing measured: a row of dots on the floor says nothing
    val measurer = rememberTextMeasurer()
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.labelSmall.copy(color = colors.onSurfaceVariant, fontFeatureSettings = "tnum")
    val tints = StringClass.entries.associateWith { stringColor(it) }
    val groups = remember(o) { o.rows.map { it.id.substringBefore('-').substringBefore('.') } }
    val scale = remember(top, style) { listOf(top, top / 2, 0.0).map { measurer.measure(String.format(Locale.US, "%.1f A", it), style) } }
    val names = remember(o, style) { groups.distinct().associateWith { measurer.measure(it, style) } }
    Canvas(
        Modifier.fillMaxWidth().height(168.dp)
            .semantics { contentDescription = "Current of every string, by inverter. ${o.summary}" }
            .pointerInput(o) {
                detectTapGestures { at ->
                    val left = scale.maxOf { it.size.width } + 8.dp.toPx()
                    o.rows.getOrNull(((at.x - left) / ((size.width - left) / o.rows.size)).toInt())?.takeIf { at.x >= left }?.let { onPick(it.id) }
                }
            },
    ) {
        val left = scale.maxOf { it.size.width } + 8.dp.toPx()
        val foot = names.values.first().size.height + 4.dp.toPx()
        val head = 6.dp.toPx()
        val height = size.height - foot - head
        val column = (size.width - left) / o.rows.size
        fun y(amps: Double) = head + height * (1f - (amps / top).toFloat())
        scale.forEachIndexed { i, text ->
            val at = y(top * (2 - i) / 2)
            drawLine(colors.outlineVariant, Offset(left, at), Offset(size.width, at), 1.dp.toPx())
            drawText(text, topLeft = Offset(0f, (at - text.size.height / 2).coerceIn(0f, size.height - foot - text.size.height)))
        }
        var start = 0
        groups.forEachIndexed { i, group ->
            if (i + 1 == groups.size || groups[i + 1] != group) {      // the cabin's name under its inverters, a line between cabins
                val text = names.getValue(group)
                val centre = left + (start + i + 1) * column / 2
                if (text.size.width <= (i + 1 - start) * column) drawText(text, topLeft = Offset(centre - text.size.width / 2, size.height - text.size.height))
                if (i + 1 < groups.size) drawLine(colors.outlineVariant, Offset(left + (i + 1) * column, head), Offset(left + (i + 1) * column, head + height), 1.dp.toPx())
                start = i + 1
            }
        }
        val r = minOf(column * 0.28f, 3.dp.toPx())
        o.rows.forEachIndexed { i, row ->
            val x = left + (i + 0.5f) * column
            // The healthy ones first, so that a weak or dead string is never hidden under them.
            for ((amps, kind) in row.amps.sortedBy { it.second == StringClass.LOW || it.second == StringClass.ZERO }) {
                drawCircle(tints.getValue(kind), r, Offset(x, y(amps)), alpha = if (kind == StringClass.NORMAL) 0.55f else 1f)
            }
        }
    }
}

/** One inverter's strings through a day: a row per string, a column per 5 minutes, darker is less current. */
@Composable
private fun StringHistoryCard(api: Api, plant: String, inverter: String, today: LocalDate) {
    var daysBack by rememberSaveable(inverter) { mutableStateOf(0) }
    val date = today.minusDays(daysBack.toLong())
    val (loaded, _) = rememberPolled("strings history:$plant:$inverter:$date", intervalMs = 10 * 60_000L) {
        api.stringHistory(plant, inverter, date.toString())
    }
    var picked by remember(inverter, date) { mutableStateOf<Pair<Int, Int>?>(null) }   // row, slot
    val history = loaded.value
    PlainCard(spacing = 8.dp) {
        Text("History", style = MaterialTheme.typography.titleSmall)
        DateArrows(date, today, onPrevious = { daysBack++ }, onNext = { daysBack-- })
        when {
            history == null -> Text(loaded.error ?: "Loading", color = MaterialTheme.colorScheme.onSurfaceVariant)
            history.rows.isEmpty() || history.time.isEmpty() -> Text("No string current recorded on this day.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            else -> {
                val top = history.rows.maxOf { r -> r.a.maxOfOrNull { it ?: 0.0 } ?: 0.0 }.coerceAtLeast(0.1)
                Text(
                    picked?.let { (row, slot) ->
                        val s = history.rows[row]
                        "MPPT ${s.label} · ${history.time[slot]} · " + (if (s.reserve) "reserve" else amps(s.a.getOrNull(slot)))
                    } ?: "Touch the picture to read a value",
                    style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"),
                )
                HistoryGrid(history, top, picked) { picked = it }
                Text(
                    "Bright is ${amps(top)}, dark is no current, hatched grey is no reading. From " +
                        (if (history.source == "logger") "the Logger4000" else "VCOM") + ".",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun HistoryGrid(history: StringHistory, top: Double, picked: Pair<Int, Int>?, onPick: (Pair<Int, Int>?) -> Unit) {
    val measurer = rememberTextMeasurer()
    val colors = MaterialTheme.colorScheme
    val dark = isSystemInDarkTheme()
    val hatch = rememberHatch(dark)
    val none = noDataFill(dark)
    val style = MaterialTheme.typography.labelSmall.copy(color = colors.onSurfaceVariant, fontFeatureSettings = "tnum")
    val labels = remember(history, style) { history.rows.map { measurer.measure(it.label, style) } }
    // Whole hours only, as many as fit.
    val hours = remember(history, style) { history.time.mapIndexedNotNull { i, t -> if (t.endsWith(":00")) i to measurer.measure(t, style) else null } }
    val rowHeight = 14.dp
    val line = with(LocalDensity.current) { labels.first().size.height.toDp() }
    val low = colors.surfaceContainerHighest
    val high = colors.primary
    Canvas(
        Modifier.fillMaxWidth().height(rowHeight * history.rows.size + line + 4.dp)
            .semantics { contentDescription = "String currents through the day, ${history.time.first()} to ${history.time.last()}" }
            .pointerInput(history) {
                fun cell(at: Offset): Pair<Int, Int>? {
                    val left = labels.maxOf { it.size.width } + 8.dp.toPx()
                    val row = (at.y / rowHeight.toPx()).toInt()
                    val slot = ((at.x - left) / ((size.width - left) / history.time.size)).toInt()
                    return if (at.x >= left && row in history.rows.indices && slot in history.time.indices) row to slot else null
                }
                detectTapGestures { onPick(cell(it)) }
            }
            .pointerInput(history) {
                detectDragGestures { change, _ ->
                    val left = labels.maxOf { it.size.width } + 8.dp.toPx()
                    val row = (change.position.y / rowHeight.toPx()).toInt().coerceIn(history.rows.indices)
                    val slot = ((change.position.x - left) / ((size.width - left) / history.time.size)).toInt().coerceIn(history.time.indices)
                    onPick(row to slot)
                }
            },
    ) {
        val left = labels.maxOf { it.size.width } + 8.dp.toPx()
        val cell = (size.width - left) / history.time.size
        val h = rowHeight.toPx()
        history.rows.forEachIndexed { r, row ->
            val y = r * h
            drawText(labels[r], topLeft = Offset(0f, y + (h - labels[r].size.height) / 2))
            val gap = if (r % 2 == 1) 2.dp.toPx() else 1.dp.toPx()        // the two inputs of an MPPT sit together
            if (row.reserve) {
                drawRect(colors.outlineVariant, Offset(left, y), Size(size.width - left, h - gap), style = Stroke(1.dp.toPx()))
                return@forEachIndexed
            }
            var missing = -1
            for (slot in 0..history.time.size) {
                val amps = row.a.getOrNull(slot)
                if (slot < history.time.size && amps != null) {
                    drawRect(lerp(low, high, (amps / top).toFloat().coerceIn(0f, 1f)), Offset(left + slot * cell, y), Size(cell + 0.5f, h - gap))
                }
                val empty = slot < history.time.size && amps == null
                if (empty && missing < 0) missing = slot
                if (!empty && missing >= 0) {                              // one hatched run per gap, not one per cell
                    val at = Offset(left + missing * cell, y)
                    val box = Size((slot - missing) * cell, h - gap)
                    drawRect(none, at, box)
                    drawRect(hatch, at, box)
                    missing = -1
                }
            }
        }
        var free = left
        for ((slot, text) in hours) {
            val x = left + slot * cell
            if (x >= free && x + text.size.width <= size.width) {
                drawText(text, topLeft = Offset(x, history.rows.size * h + 4.dp.toPx()))
                free = x + text.size.width + 8.dp.toPx()
            }
        }
        picked?.let { (row, slot) ->
            drawRect(colors.onSurface, Offset(left + slot * cell, row * h), Size(maxOf(cell, 2.dp.toPx()), h - 1.dp.toPx()), style = Stroke(1.5.dp.toPx()))
        }
    }
}
