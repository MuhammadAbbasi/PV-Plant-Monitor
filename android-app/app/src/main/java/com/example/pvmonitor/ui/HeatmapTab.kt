package com.example.pvmonitor.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.FilterChip
import com.example.pvmonitor.logic.heatTop
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.pvmonitor.data.HeatmapResponse
import com.example.pvmonitor.logic.findCell
import com.example.pvmonitor.logic.medianDeviation
import com.example.pvmonitor.logic.sourceChar
import java.time.LocalDate
import java.util.Locale

@Composable
internal fun HeatmapTab(
    loaded: Loaded<HeatmapResponse>,
    date: LocalDate,
    today: LocalDate,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onRetry: () -> Unit,
) {
    var showSource by rememberSaveable { mutableStateOf(false) }
    var worstFirst by rememberSaveable { mutableStateOf(false) }
    val shown = held(loaded)
    // Plant, date, inverter and time of the selected cell. Not indices: the first slot can move between polls.
    // Not read here: a drag recomposes the readout and nothing else.
    val picked = rememberSaveable { mutableStateOf<List<String>?>(null) }
    // Fixed whatever it says, so that the grid never moves. With large fonts the source takes a line of its own.
    val readoutHeight = with(LocalDensity.current) {
        val lines = if (fontScale > 1.15f) 2 else 1
        MaterialTheme.typography.titleLarge.lineHeight.toDp() + MaterialTheme.typography.bodySmall.lineHeight.toDp() * lines
    }

    var full by rememberSaveable { mutableStateOf(false) }
    // The same page twice: every inverter in half the screen, or full screen with a readable row each.
    val page: @Composable (Boolean) -> Unit = { fullScreen ->
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // A short window (landscape phone) scrolls the page and gives the grid a usable height of its own.
        val short = maxHeight < 480.dp
        val half = (maxHeight * 0.5f).coerceAtLeast(168.dp)
        // There the readout and the grid fit the window together, so that a scrubbing finger can reach every edge.
        val shortGrid = (maxHeight - readoutHeight - 24.dp).coerceAtLeast(168.dp) // 160 and under is the preview
        Column(
            (if (short) Modifier.verticalScroll(rememberScrollState()) else Modifier).fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            loaded.error?.let { ErrorBanner(it, onRetry) }
            DateArrows(date, today, onPrevious, onNext)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(selected = showSource, onClick = { showSource = !showSource }, label = { Text("Show source") })
                FilterChip(selected = worstFirst, onClick = { worstFirst = !worstFirst }, label = { Text("Worst first") })
                Spacer(Modifier.weight(1f))
                AssistChip(onClick = { full = !fullScreen }, label = { Text(if (fullScreen) "Close" else "Full screen") })
            }
            CellReadout(shown, date.toString(), picked, Modifier.fillMaxWidth().height(readoutHeight))
            val body = when {
                short -> Modifier.fillMaxWidth().height(shortGrid)
                fullScreen -> Modifier.fillMaxWidth().weight(1f)
                else -> Modifier.fillMaxWidth().height(half)
            }
            when {
                shown == null && loaded.error != null ->
                    Box(body, contentAlignment = Alignment.Center) { Text("Could not load the heatmap") }
                shown == null -> Placeholder(null, body)
                shown.time.isEmpty() || shown.inverters.isEmpty() ->
                    Box(body, contentAlignment = Alignment.Center) { Text("No data for this day") }
                else -> Heatmap(
                    shown, showSource, worstFirst,
                    body.alpha(if (loaded.value == null || loaded.error != null || shown.state == "stale") OLD_ALPHA else 1f),
                    picked,
                    fitRows = !fullScreen,
                )
            }
            HeatmapLegend(hasLogger(shown?.plant.orEmpty()), shown?.let(::heatTop) ?: 1.0)
        }
    }
    }
    page(false)
    if (full) Dialog(onDismissRequest = { full = false }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize().ambient(), color = Color.Transparent, contentColor = MaterialTheme.colorScheme.onBackground) { page(true) }
    }
}

/** The selected cell's values, above the grid. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CellReadout(data: HeatmapResponse?, date: String, picked: MutableState<List<String>?>, modifier: Modifier) {
    val selection = picked.value
    // Rows in payload order here, so the row is the inverter index.
    val cell = remember(data, selection) { data?.let { findCell(it, it.inverters.indices.toList(), selection) } }
    // Another day, or an inverter or time the payload no longer has. No payload yet (loading, rotation) says nothing.
    if (selection != null && (selection[1] != date || (data != null && cell == null))) SideEffect { picked.value = null }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val small = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum")
    if (data == null || cell == null) {
        val hint = "Touch or drag the heatmap to read values"
        val fingers = "Two fingers move and zoom"
        Column(modifier.quietly("$hint. $fingers."), verticalArrangement = Arrangement.Center) {
            Text(hint, style = small, color = muted, maxLines = 1)
            Text(fingers, style = small, color = muted, maxLines = 1)
        }
        return
    }
    val id = data.inverters[cell.row].id
    val kw = data.kw[id]?.getOrNull(cell.slot)
    val kwp = data.inverters[cell.row].kwp?.takeIf { it > 0 }
    val title = "$id · ${data.time[cell.slot]}"
    val power = kw?.let { String.format(Locale.US, "%,.1f kW", it) } ?: "No data"
    val specific = if (kw == null || kwp == null) "—" else String.format(Locale.US, "%.2f", kw / kwp)
    val deviation = remember(data, cell) {
        medianDeviation(data, cell.row, cell.slot)?.let { String.format(Locale.US, "%+.0f %%", it).replace('-', '−') } ?: "—"
    }
    val (source, color) = when (sourceChar(data, cell.row, cell.slot)) {
        'v' -> "VCOM" to SourceBlue
        'l' -> "Logger4000" to LoggerOrange
        else -> "None" to NoDataGrey
    }
    val facts = "$specific kW/kWp · $deviation vs median"
    Column(modifier.quietly("$title, $power, $facts, source $source")) {
        Row(Modifier.fillMaxWidth().weight(1f), verticalAlignment = Alignment.CenterVertically) {
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"), maxLines = 1)
            Text(power, style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum"), maxLines = 1)
        }
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(facts, style = small, color = muted, maxLines = 1)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Canvas(Modifier.padding(end = 4.dp).size(10.dp)) { drawRect(color) }
                Text(source, style = small, maxLines = 1)
            }
        }
    }
}

/** One spoken description, announced politely as it changes. */
private fun Modifier.quietly(text: String) = clearAndSetSemantics {
    liveRegion = LiveRegionMode.Polite
    contentDescription = text
}
