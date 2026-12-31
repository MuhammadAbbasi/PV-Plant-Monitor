package com.example.pvmonitor.ui

import com.example.pvmonitor.logic.offTarget
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Size
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.example.pvmonitor.data.Api
import com.example.pvmonitor.data.Tracker
import com.example.pvmonitor.data.TrackerHistory
import com.example.pvmonitor.data.text
import com.example.pvmonitor.logic.TRACKER_OFFLINE_S
import com.example.pvmonitor.logic.TRACKER_TOTAL
import com.example.pvmonitor.logic.TrackerState
import com.example.pvmonitor.logic.ageLabel
import com.example.pvmonitor.logic.clock
import com.example.pvmonitor.logic.plantNow
import com.example.pvmonitor.logic.secondsAgo
import com.example.pvmonitor.logic.serverTime
import com.example.pvmonitor.logic.trackerState
import com.example.pvmonitor.logic.trackerText
import java.time.Duration
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlinx.coroutines.delay

private class Row1(val tracker: Tracker, val state: TrackerState)

/** Everything derived from one payload, so scrolling 370 rows computes nothing. */
private class Fleet(trackers: List<Tracker>, now: LocalDateTime) {
    val all: List<Row1>
    val problems: List<Row1>
    val newestAge: Long?
    val silent = (TRACKER_TOTAL - trackers.size).coerceAtLeast(0) // the server drops rows older than 24 h
    val tracking: Int
    val stopped: Int
    val alarm: Int
    val checking: Int
    val mode: Int
    val offline: Int
    val byNumber: Map<Int, Row1>

    init {
        all = trackers.map { Row1(it, trackerState(it.alarm, it.mode, it.actual, it.target, it.lastUpdate, now, it.stop, it.planned != null)) }
            .sortedBy { it.tracker.number ?: Int.MAX_VALUE }
        problems = all.filter { it.state != TrackerState.TRACKING }.sortedBy { it.state }
        byNumber = all.filter { it.tracker.number != null }.associateBy { it.tracker.number!! }
        newestAge = trackers.mapNotNull { secondsAgo(it.lastUpdate, now) }.minOrNull()
        tracking = all.size - problems.size
        stopped = problems.count { it.state == TrackerState.STOPPED }
        alarm = problems.count { it.state == TrackerState.ALARM }
        checking = problems.count { it.state == TrackerState.SUSPECTED }
        mode = problems.count { it.state == TrackerState.MODE }
        offline = problems.count { it.state == TrackerState.OFFLINE } + silent
    }
}

/** Modes are set by someone or by the system, so they are not faults: violet to orange, apart from the status colours. */
@Composable
internal fun modeTint(mode: String?): Color {
    val dark = isSystemInDarkTheme()
    return when (mode?.trim()?.uppercase()) {
        "MM" -> if (dark) Color(0xFFC9A2FF) else Color(0xFF8E3FD1)       // violet
        "SAM" -> if (dark) Color(0xFFF28CC8) else Color(0xFFC2338F)      // magenta
        "WM" -> if (dark) Color(0xFFFF9E6B) else Color(0xFFD9541E)       // orange: the wind decided
        else -> if (dark) Color(0xFFFF9DB5) else Color(0xFFD6456E)       // rose: any other mode, or none
    }
}

/** A mode is a plain dot in its colour, as on the tracker lights: it is a setting, not a finding. */
private val Dot: ImageVector = ImageVector.Builder("Dot", 24.dp, 24.dp, 24f, 24f).apply {
    path(fill = SolidColor(Color.Black)) {
        moveTo(12f, 5f)
        arcToRelative(7f, 7f, 0f, true, true, 0f, 14f)
        arcToRelative(7f, 7f, 0f, true, true, 0f, -14f)
        close()
    }
}.build()

/** Red only for a confirmed stop or the tracker's own alarm; yellow while the next reading has to confirm. */
@Composable
private fun look(state: TrackerState, mode: String? = null) = when (state) {
    TrackerState.STOPPED, TrackerState.ALARM -> Icons.Filled.Warning to criticalTint
    TrackerState.SUSPECTED -> Icons.Filled.Info to warningTint
    TrackerState.MODE -> Dot to modeTint(mode)
    TrackerState.PLANNED -> Icons.Filled.DateRange to SourceBlue
    TrackerState.OFFLINE -> Icons.Filled.Clear to neutralTint
    TrackerState.TRACKING -> Icons.Filled.CheckCircle to okTint
}

private fun degrees(v: Double?) = v?.let { String.format(Locale.US, "%.1f°", it) } ?: "—"

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TrackersTab(api: Api) {
    val env = LocalPollEnv.current
    val (trackers, refreshTrackers) = rememberPolled("trackers") { api.trackers() }
    val (link, refreshLink) = rememberPolled("link") { api.linkStatus() }
    var showAll by rememberSaveable { mutableStateOf(false) }
    var picked by rememberSaveable { mutableStateOf<String?>(null) }
    // States age on their own: when the site stops sending, the same answer keeps arriving.
    val now by produceState(plantNow().truncatedTo(ChronoUnit.MINUTES)) {
        while (true) {
            delay(10_000)
            value = plantNow().truncatedTo(ChronoUnit.MINUTES)
        }
    }
    val fleet = remember(trackers.value, now) { trackers.value?.let { Fleet(it, now) } }
    val error = trackers.error ?: link.error
    val refresh = {
        env.cache.values.remove(HISTORY_KEY) // the next tapped tracker loads it again
        refreshTrackers()
        refreshLink()
    }

    ScreenList(trackers.loading || link.loading, refresh, spacing = 8.dp) {
        error?.let { item(key = "error") { ErrorBanner(it, refresh) } }
        // The site sends by itself every half hour; this asks the plant PC for a reading now.
        item(key = "read") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PlantPcReads(api, reveal = {}, sources = listOf("tracker" to "Tracker reading")) { refresh() }
            }
        }
        if (fleet == null) {
            item(key = "wait") { NoValueYet(trackers.error) }
            return@ScreenList
        }
        val old = fleet.newestAge == null || fleet.newestAge > TRACKER_OFFLINE_S
        val dim = if (trackers.error != null || old) OLD_ALPHA else 1f
        item(key = "header") {
            PlainCard {
                // Not the plant's age chip (top bar): trackers arrive separately from production data.
                if (old && fleet.newestAge != null) {
                    Notice("Tracker data last updated ${ageLabel(fleet.newestAge)}")
                }
                // Two and two with large fonts, instead of three and a leftover.
                val large = LocalDensity.current.fontScale > 1.1f
                FlowRow(
                    Modifier.fillMaxWidth().alpha(dim), horizontalArrangement = Arrangement.SpaceBetween,
                    maxItemsInEachRow = if (large) 2 else 4,
                ) {
                    val cell = if (large) Modifier.weight(1f) else Modifier
                    Count("Tracking", fleet.tracking, TrackerState.TRACKING, cell)
                    Count("Stopped", fleet.stopped + fleet.alarm, TrackerState.STOPPED, cell)
                    Count("Checking", fleet.checking, TrackerState.SUSPECTED, cell)
                    Count("Offline", fleet.offline, TrackerState.OFFLINE, cell)
                }
                // Modes are named one by one, each in its colour, only when some tracker is in one.
                val modes = fleet.all.filter { it.state == TrackerState.MODE }.groupBy { it.tracker.mode?.trim().orEmpty().ifEmpty { "No mode" } }
                val planned = fleet.all.count { it.state == TrackerState.PLANNED }
                if (modes.isNotEmpty() || planned > 0) FlowRow(Modifier.alpha(dim), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    if (planned > 0) IconLabel(Icons.Filled.DateRange, SourceBlue, "$planned in planned work")
                    for ((name, rows) in modes.toSortedMap()) IconLabel(Dot, modeTint(rows.first().tracker.mode), "${rows.size} $name")
                }
                val heartbeat = secondsAgo(link.value?.lastHeartbeat.text)
                // Not a second "old" line under the first one, when the whole link is silent.
                if (!old || (heartbeat != null && heartbeat <= TRACKER_OFFLINE_S)) {
                    Text("Last received ${heartbeat?.let(::ageLabel) ?: "—"}", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }

        items(NCUS, key = { it.first }) { (name, range) ->
            NcuLeds(name, range, fleet.byNumber, Modifier.alpha(dim)) { picked = it.tracker.key }
        }
        item(key = "filter") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(!showAll, { showAll = false }, { Text("Problems (${fleet.problems.size})") })
                FilterChip(showAll, { showAll = true }, { Text("All (${fleet.all.size})") })
            }
        }
        if (fleet.silent > 0) item(key = "silent") {
            Text(
                if (fleet.all.isEmpty()) "No tracker has sent data in the last 24 hours."
                else "${fleet.silent} trackers have sent nothing in 24 hours: counted as offline, not listed.",
            )
        }
        val rows = if (showAll) fleet.all else fleet.problems
        if (rows.isEmpty() && fleet.silent == 0) item(key = "none") { EmptyState("No problem trackers", good = true) }
        items(rows, key = { it.tracker.key }) { row ->
            // An offline unit's angles are old even while the rest of the fleet is fresh.
            val rowOld = row.state == TrackerState.OFFLINE || dim < 1f
            TrackerRow(row, rowOld) { picked = row.tracker.key }
        }
    }

    val row = picked?.let { key -> fleet?.all?.firstOrNull { it.tracker.key == key } }
    if (row != null) {
        val shared = fleet!!.all.count { it.tracker.historyKey == row.tracker.historyKey } > 1
        HistorySheet(api, row.tracker, shared) { picked = null }
    }
}

@Composable
private fun Count(label: String, value: Int, state: TrackerState, modifier: Modifier) {
    val (icon, tint) = look(state)
    Column(modifier.padding(end = 8.dp).semantics(mergeDescendants = true) {}) {
        Text("$value", style = MaterialTheme.typography.displaySmall.copy(fontFeatureSettings = "tnum"))
        IconLabel(icon, tint, label)
    }
}

@Composable
private fun IconLabel(icon: ImageVector, tint: androidx.compose.ui.graphics.Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, contentDescription = null, Modifier.size(16.dp), tint = tint)
        Spacer(Modifier.width(4.dp))
        Text(label, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun TrackerRow(row: Row1, old: Boolean, onClick: () -> Unit) {
    val t = row.tracker
    val muted = mutedOn(old)
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth().alpha(if (old) OLD_ALPHA else 1f), colors = cardColors(), border = glassBorder()) {
        Row(Modifier.heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(t.name, style = MaterialTheme.typography.titleSmall)
                if (t.unit.isNotEmpty()) Text(t.unit, style = MaterialTheme.typography.bodySmall, color = muted)
                val (icon, tint) = look(row.state, t.mode)
                IconLabel(icon, tint, trackerText(row.state, t.mode, offTarget(t.actual, t.target)))
                Text("Updated ${clock(t.lastUpdate) ?: "—"}", style = MaterialTheme.typography.bodySmall, color = muted)
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(degrees(t.actual), style = MaterialTheme.typography.headlineSmall.copy(fontFeatureSettings = "tnum"))
                Text("target ${degrees(t.target)}", style = MaterialTheme.typography.bodySmall, color = muted)
            }
        }
    }
}

/** As the web dashboard splits the plant-wide numbers. */
private val NCUS = listOf("NCU 1" to 1..121, "NCU 2" to 122..243, "NCU 3" to 244..TRACKER_TOTAL)

/** One light per tracker, in number order; a tracker that has sent nothing is an offline light. Tap one for its history. */
@Composable
private fun NcuLeds(name: String, range: IntRange, byNumber: Map<Int, Row1>, modifier: Modifier, onPick: (Row1) -> Unit) {
    val tints = TrackerState.entries.associateWith { look(it).second }
    val modeTints = range.mapNotNull { byNumber[it] }.filter { it.state == TrackerState.MODE }
        .map { it.tracker.mode }.distinct().associateWith { modeTint(it) }
    val states = range.map { byNumber[it]?.state ?: TrackerState.OFFLINE }
    val problems = states.count { it != TrackerState.TRACKING }
    val counts = if (problems == 0) "all tracking" else TrackerState.entries.filter { it != TrackerState.TRACKING }
        .mapNotNull { s -> states.count { it == s }.takeIf { it > 0 }?.let { "$it ${s.label.lowercase()}" } }.joinToString(" · ")
    PlainCard(modifier) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(name, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            Text("${range.first}–${range.last} · $counts", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val cols = (maxWidth / 20.dp).toInt().coerceAtLeast(1)
            val cell = maxWidth / cols
            Canvas(
                Modifier.fillMaxWidth().height(cell * ceil(states.size / cols.toFloat()).toInt())
                    .semantics { contentDescription = "$name, trackers ${range.first} to ${range.last}: $counts" }
                    .pointerInput(cols, byNumber) {
                        detectTapGestures { at ->
                            val side = size.width / cols.toFloat()
                            val i = (at.y / side).toInt() * cols + (at.x / side).toInt().coerceAtMost(cols - 1)
                            byNumber[range.first + i]?.takeIf { range.first + i in range }?.let(onPick)
                        }
                    },
            ) {
                val side = size.width / cols
                states.forEachIndexed { i, state ->
                    val centre = Offset((i % cols + 0.5f) * side, (i / cols + 0.5f) * side)
                    val r = side * 0.32f
                    when (state) {  // shape as well as colour: a square is stopped, a ring is waiting for the next reading
                        TrackerState.STOPPED, TrackerState.ALARM -> drawRect(tints.getValue(state), centre - Offset(r, r), Size(2 * r, 2 * r))
                        TrackerState.SUSPECTED -> drawCircle(tints.getValue(state), r * 0.8f, centre, style = Stroke(r * 0.45f))
                        TrackerState.MODE -> drawCircle(modeTints[byNumber[range.first + i]?.tracker?.mode] ?: tints.getValue(state), r, centre)
                        else -> drawCircle(tints.getValue(state), r, centre)
                    }
                }
            }
        }
    }
}

private const val HISTORY_KEY = "trackerHistory"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HistorySheet(api: Api, tracker: Tracker, shared: Boolean, onDismiss: () -> Unit) {
    // ponytail: every tracker's 36 h in one answer, loaded at a tap and kept for 30 minutes;
    // a per-tracker route if the payload gets too big for the phone's connection.
    val (history, refresh) = rememberPolled(HISTORY_KEY, intervalMs = 30 * 60_000L) { api.trackerHistory() }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 24.dp, end = 24.dp, bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("${tracker.name} · last 36 hours", style = MaterialTheme.typography.titleMedium)
            if (tracker.unit.isNotEmpty()) Text(tracker.unit, style = MaterialTheme.typography.bodySmall)
            history.error?.let { ErrorBanner(it, refresh) }
            if (shared) Text("The site reports this tracker number twice: the history may mix two trackers.")
            val data = history.value
            val body = Modifier.fillMaxWidth().height(220.dp)
            val angles = data?.byNumber?.get(tracker.historyKey)
            when {
                data == null && history.error == null -> Skeleton(body)
                data == null -> Text("Could not load the history")
                angles == null || (angles.actual + angles.target).all { it == null } -> Text("No history for this tracker")
                else -> {
                    AngleChart(data, angles.actual, angles.target, body)
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        LegendItem("Actual angle", MaterialTheme.colorScheme.primary)
                        LegendItem("Target angle", warningTint)
                    }
                }
            }
        }
    }
}

/** Degrees over real time; a missing value is a gap, never a 0. */
@Composable
private fun AngleChart(data: TrackerHistory, actual: List<Double?>, target: List<Double?>, modifier: Modifier) {
    val measurer = rememberTextMeasurer()
    val style = TextStyle(color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = MaterialTheme.typography.labelSmall.fontSize)
    val grid = MaterialTheme.colorScheme.outlineVariant
    val actualColor = MaterialTheme.colorScheme.primary
    val targetColor = warningTint
    val cross = MaterialTheme.colorScheme.onSurface
    val times = remember(data) { data.times.map(::serverTime) }
    val known = times.filterNotNull()
    if (known.isEmpty()) {
        Text("No history for this tracker")
        return
    }
    val values = (actual + target).filterNotNull()
    val low = floor(values.min() / 10) * 10
    val high = maxOf(ceil(values.max() / 10) * 10, low + 10)
    val span = Duration.between(known.first(), known.last()).seconds.coerceAtLeast(1).toFloat()
    val description = "Tracker angle from ${degrees(values.min())} to ${degrees(values.max())}, " +
        "latest actual ${degrees(actual.lastOrNull { it != null })}, latest target ${degrees(target.lastOrNull { it != null })}"

    // The finger's place as a fraction of the plot; the reading shown is the one nearest in time.
    var touched by remember(data) { mutableStateOf<Float?>(null) }
    val picked = touched?.let { f ->
        val at = known.first().plusSeconds((f * span).toLong())
        times.indices.filter { times[it] != null }.minByOrNull { abs(Duration.between(times[it], at).seconds) }
    }
    Readout(
        picked?.let { i ->
            listOfNotNull(
                times[i]?.format(DateTimeFormatter.ofPattern("d MMM HH:mm", Locale.US)),
                "actual ${degrees(actual.getOrNull(i))}", "target ${degrees(target.getOrNull(i))}",
            ).joinToString(" · ")
        },
        "Touch the graph to read the angles at a time",
    )
    var plotLeft by remember { mutableStateOf(0f) }
    Canvas(
        modifier.semantics { contentDescription = description }
            .scrub(data) { x, width -> touched = ((x - plotLeft) / (width - plotLeft).coerceAtLeast(1f)).coerceIn(0f, 1f) },
    ) {
        val labels = listOf(low, (low + high) / 2, high).map { it to measurer.measure("${it.toInt()}°", style) }
        val left = labels.maxOf { it.second.size.width } + 8.dp.toPx()
        plotLeft = left
        val line = labels[0].second.size.height.toFloat()
        val top = line / 2
        val bottom = size.height - line - 8.dp.toPx()
        fun x(i: Int) = times[i]?.let { left + (size.width - left) * Duration.between(known.first(), it).seconds / span }
        fun y(v: Double) = bottom - (bottom - top) * ((v - low) / (high - low)).toFloat()
        for ((v, text) in labels) {
            drawLine(grid, Offset(left, y(v)), Offset(size.width, y(v)))
            drawText(text, topLeft = Offset(0f, y(v) - text.size.height / 2))
        }
        val first = measurer.measure(clock(known.first().toString()).orEmpty(), style)
        val last = measurer.measure(clock(known.last().toString()).orEmpty(), style)
        drawText(first, topLeft = Offset(left, size.height - first.size.height))
        drawText(last, topLeft = Offset(size.width - last.size.width, size.height - last.size.height))
        fun curve(series: List<Double?>, stroke: Stroke, color: androidx.compose.ui.graphics.Color) {
            val path = Path()
            var down = false
            for (i in times.indices) {
                val v = series.getOrNull(i)
                val px = x(i)
                if (v == null || px == null) {
                    down = false
                    continue
                }
                if (down) path.lineTo(px, y(v)) else path.moveTo(px, y(v))
                down = true
                // a value with gaps on both sides has no line to show it
                if (series.getOrNull(i - 1) == null && series.getOrNull(i + 1) == null) drawCircle(color, 3.dp.toPx(), Offset(px, y(v)))
            }
            drawPath(path, color, style = stroke)
        }
        // Target first and thinner, so where the tracker follows it the actual line lies on top and both stay readable.
        curve(target, Stroke(2.dp.toPx()), targetColor)
        curve(actual, Stroke(3.dp.toPx()), actualColor)
        picked?.let { i ->
            val px = x(i) ?: return@let
            drawLine(cross, Offset(px, top), Offset(px, bottom))
            target.getOrNull(i)?.let { drawCircle(targetColor, 4.dp.toPx(), Offset(px, y(it))) }
            actual.getOrNull(i)?.let { drawCircle(actualColor, 4.dp.toPx(), Offset(px, y(it))) }
        }
    }
}
