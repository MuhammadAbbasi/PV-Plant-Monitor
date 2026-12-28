package com.example.pvmonitor.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.example.pvmonitor.data.ChartResponse
import com.example.pvmonitor.data.EnergyDay
import com.example.pvmonitor.logic.Source
import com.example.pvmonitor.logic.energy
import com.example.pvmonitor.logic.kw
import com.example.pvmonitor.logic.loggerRanges
import com.example.pvmonitor.logic.segments
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt

private val VcomBlue = Color(0xFF1E6FD9)
private const val POA_TOP = 1200.0

/** Thin and faded: POA is the reference, power is the subject. Amber needs more of itself on white. */
private val poaColor: Color @Composable get() = WarningAmber.copy(alpha = if (isSystemInDarkTheme()) 0.6f else 0.75f)
private const val MANY_RINGS = 8 // above this the source is flapping and full-size rings would run together
private val PLOT_HEIGHT = 230.dp
private val DASHES = floatArrayOf(12f, 8f)

private fun minutes(hhmm: String?): Int? {
    val parts = hhmm?.split(':') ?: return null
    val h = parts.getOrNull(0)?.toIntOrNull() ?: return null
    val m = parts.getOrNull(1)?.toIntOrNull() ?: return null
    return h * 60 + m
}

/**
 * 5-minute slot indices shown on the X axis: sunrise − 30 min … sunset + 30 min (the whole day if unknown),
 * widened to every slot that has production or came from Logger4000, so a night run is never off the graph.
 */
internal fun chartWindow(
    sunrise: String?, sunset: String?, slots: Int,
    power: List<Double?> = emptyList(), source: String = "",
): IntRange {
    val last = (slots - 1).coerceAtLeast(1)
    var from = (minutes(sunrise)?.let { (it - 30) / 5 } ?: 0).coerceIn(0, last - 1)
    var to = (minutes(sunset)?.let { (it + 30 + 4) / 5 } ?: last).coerceIn(from + 1, last)
    for (i in 0..last) {
        val logger = source.getOrNull(i) == 'l'
        if (!logger && (power.getOrNull(i) ?: 0.0) <= 0.0) continue
        from = minOf(from, i, last - 1)
        to = maxOf(to, if (logger) minOf(i + 1, last) else i) // a logger slot is drawn up to the next one
    }
    return from..to
}

/** Left-axis ticks: round steps from 0, with the plant capacity as the top one. */
internal fun kwTicks(capacity: Double): List<Double> {
    val step = niceCeil(capacity / 5.5)
    return generateSequence(0.0) { it + step }.takeWhile { it < capacity - step / 2 }.toList() + capacity
}

private fun wm2(v: Double?) = v?.let { "${it.roundToInt()} W/m²" } ?: "— W/m²"

private fun sourceName(c: Char?) = when (c) {
    'v' -> "VCOM"
    'l' -> "Logger4000"
    else -> "no data"
}

private fun chartSummary(chart: ChartResponse): String {
    var peak = -1
    chart.powerKw.forEachIndexed { i, v -> if (v != null && (peak < 0 || v > chart.powerKw[peak]!!)) peak = i }
    val ranges = loggerRanges(chart.source, chart.time)
    return "Power and irradiance graph for ${chart.date}. " +
        (if (peak < 0) "No power values. " else "Peak ${kw(chart.powerKw[peak])} at ${chart.time.getOrElse(peak) { "?" }}. ") +
        when {
            ranges.isNotEmpty() -> "Logger4000 data ${ranges.joinToString()}."
            hasLogger(chart.plant) -> "No Logger4000 data."
            else -> ""
        }
}

/** Touch position -> the caller's index, on tap and on horizontal drag (vertical drags still scroll the page). */
internal fun Modifier.scrub(key: Any, onX: (x: Float, width: Float) -> Unit) = this
    .pointerInput(key) { detectTapGestures { onX(it.x, size.width.toFloat()) } }
    .pointerInput(key) {
        detectHorizontalDragGestures { change, _ -> onX(change.position.x, size.width.toFloat()) }
    }

private fun DrawScope.label(t: TextLayoutResult, x: Float, y: Float, anchor: Float = 0f) { // anchor: 0 left, 0.5 centre, 1 right
    drawText(t, topLeft = Offset((x - t.size.width * anchor).coerceIn(0f, (size.width - t.size.width).coerceAtLeast(0f)), y))
}

private fun number(v: Double) = String.format(Locale.US, "%,.0f", v)

/** Where slot and value land, shared by the drawing, the crosshair and the finger. */
private class Plot(val left: Float, val right: Float, val top: Float, val bottom: Float, val window: IntRange) {
    val step = (right - left) / (window.last - window.first)
    fun x(slot: Int) = left + (slot - window.first) * step
    fun y(v: Double, max: Double) = bottom - (bottom - top) * (v / max).toFloat().coerceIn(0f, 1f)
    fun slot(px: Float) = (window.first + ((px - left) / step).roundToInt()).coerceIn(window.first, window.last)
}

private class Curve(val color: Color, val line: Path, val area: Path, val dots: List<Offset>, val dashed: Boolean)

/** One polyline over [from, to) and the area under it; a null breaks both, a lone value becomes a dot. */
private fun Plot.curve(values: List<Double?>, from: Int, to: Int, max: Double, color: Color, dashed: Boolean = false): Curve {
    val line = Path()
    val area = Path()
    val dots = mutableListOf<Offset>()
    var count = 0
    var last = Offset.Zero
    fun finish() {
        if (count == 1) dots += last
        if (count > 0) {
            area.lineTo(last.x, bottom)
            area.close()
        }
        count = 0
    }
    for (k in maxOf(from, window.first) until minOf(to, window.last + 1)) {
        val v = values.getOrNull(k)
        if (v == null) {
            finish()
            continue
        }
        last = Offset(x(k), y(v, max))
        if (count == 0) {
            line.moveTo(last.x, last.y)
            area.moveTo(last.x, bottom)
        } else {
            line.lineTo(last.x, last.y)
        }
        area.lineTo(last.x, last.y)
        count++
    }
    finish()
    return Curve(color, line, area, dots, dashed)
}

@Composable
internal fun Readout(text: String?, hint: String) {
    Text(
        text ?: hint,
        style = if (text == null) MaterialTheme.typography.bodySmall
        else MaterialTheme.typography.titleSmall.copy(fontFeatureSettings = "tnum"),
        color = if (text == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
        minLines = 1,
        maxLines = 2, // one line at normal font sizes; large fonts wrap instead of clipping
    )
}

@Composable
private fun PowerReadout(chart: ChartResponse, picked: State<Int?>) {
    val i = picked.value?.takeIf { it in chart.time.indices }
    Readout(
        i?.let {
            "${chart.time[it]} · ${kw(chart.powerKw.getOrNull(it))} · ${wm2(chart.poaWm2.getOrNull(it))} · " +
                sourceName(chart.source.getOrNull(it))
        },
        "Touch or drag the graph to read values",
    )
}

/** Plant power and POA for one day. Give it a height: the plot takes what the text lines leave. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PowerChart(chart: ChartResponse, modifier: Modifier = Modifier) {
    // Read only by the readout and the crosshair layer: dragging redraws those and nothing else.
    val picked = rememberSaveable(chart.plant, chart.date) { mutableStateOf<Int?>(null) }
    val window = remember(chart) {
        chartWindow(chart.sunrise, chart.sunset, chart.time.size, chart.powerKw, chart.source)
    }
    val capacity = remember(chart) {
        chart.capacityKwp?.takeIf { it > 0 } ?: chart.powerKw.filterNotNull().maxOrNull()?.takeIf { it > 0 } ?: 1.0
    }
    val runs = remember(chart) { segments(chart.source.take(chart.time.size)) }
    val ranges = remember(chart) { loggerRanges(chart.source, chart.time) }
    val summary = remember(chart) { chartSummary(chart) }

    val measurer = rememberTextMeasurer()
    val axis = MaterialTheme.typography.labelSmall.copy(
        color = MaterialTheme.colorScheme.onSurfaceVariant, fontFeatureSettings = "tnum",
    )
    val grid = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)
    val cross = MaterialTheme.colorScheme.onSurface
    val poaInk = poaColor
    val density = LocalDensity.current
    // Margins sized from the widest axis label, so large system fonts do not clip.
    val margins = remember(measurer, axis, capacity, density) {
        with(density) {
            val line = measurer.measure("0", axis).size.height
            floatArrayOf(
                measurer.measure(number(capacity), axis).size.width + 6.dp.toPx(),
                measurer.measure(number(POA_TOP), axis).size.width + 6.dp.toPx(),
                line + 6.dp.toPx(),
                line + 6.dp.toPx(),
            )
        }
    }
    fun plot(width: Float, height: Float) =
        Plot(margins[0], width - margins[1], margins[2], height - margins[3], window)

    // Held as state so that a refresh in the middle of a drag does not restart the gesture.
    val onScrub by rememberUpdatedState<(Float, Float) -> Unit> { x, width -> picked.value = plot(width, 0f).slot(x) }

    BoxWithConstraints(modifier) {
    // Given a height (full screen) the plot fills it; in a scrolling page it has a fixed one.
    val fill = constraints.hasBoundedHeight
    val wide = maxWidth > 560.dp
    Column(if (fill) Modifier.fillMaxSize() else Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PowerReadout(chart, picked)
        val plotHeight = if (fill) Modifier.weight(1f) else Modifier.height(PLOT_HEIGHT)
        Box(
            Modifier.fillMaxWidth().then(plotHeight)
                .semantics { contentDescription = summary }
                .scrub(chart.plant + chart.date) { x, width -> onScrub(x, width) },
        ) {
            Spacer(
                Modifier.fillMaxSize().drawWithCache {
                    val p = plot(size.width, size.height)
                    val dash = PathEffect.dashPathEffect(DASHES)
                    val ticks = kwTicks(capacity)
                    val kwLabels = ticks.map { measurer.measure(number(it), axis) }
                    val poaLabels = (0..4).map { measurer.measure(number(POA_TOP * it / 4), axis) }
                    val kwUnit = measurer.measure("kW", axis)
                    val poaUnit = measurer.measure("W/m²", axis)
                    // Full hours, spaced so the labels never touch.
                    val hours = ceil(measurer.measure("00:00", axis).size.width * 1.4f / (p.step * 12)).toInt().coerceAtLeast(1)
                    val times = window.filter { it % (12 * hours) == 0 }
                        .map { it to measurer.measure(chart.time.getOrElse(it) { "" }, axis) }
                    val bands = runs.filter { it.source == Source.LOGGER }.mapNotNull { run ->
                        val a = p.x(run.start).coerceIn(p.left, p.right)
                        val b = p.x(run.endExclusive).coerceIn(p.left, p.right)
                        a to b
                    }
                    // A run of one or two slots is too short to show a dash: ring its points instead.
                    val shortRuns = runs.filter { it.source == Source.LOGGER && it.endExclusive - it.start <= 2 }
                        .flatMap { run -> (run.start until run.endExclusive).toList() }
                        .filter { it in window }
                        .mapNotNull { k -> chart.powerKw.getOrNull(k)?.let { Offset(p.x(k), p.y(it, capacity)) } }
                    val poa = p.curve(chart.poaWm2, 0, chart.time.size, POA_TOP, poaInk)
                    val power = runs.mapIndexedNotNull { n, run ->
                        if (run.source == Source.NONE || run.endExclusive <= window.first) return@mapIndexedNotNull null
                        // Reach the next run's first point, so a change of source is not a hole; a NONE run stays a gap.
                        val joins = runs.getOrNull(n + 1)?.let { it.source != Source.NONE } == true
                        val logger = run.source == Source.LOGGER
                        p.curve(
                            chart.powerKw, run.start, run.endExclusive + if (joins) 1 else 0, capacity,
                            if (logger) LoggerOrange else VcomBlue, dashed = logger,
                        )
                    }
                    val fills = power.map {
                        Brush.verticalGradient(listOf(it.color.copy(alpha = 0.22f), it.color.copy(alpha = 0.02f)), p.top, p.bottom)
                    }
                    val ring = (if (shortRuns.size > MANY_RINGS) 2.dp else 4.dp).toPx()
                    val ringLine = if (shortRuns.size > MANY_RINGS) Stroke(1.dp.toPx()) else Stroke(2.dp.toPx())
                    val thin = Stroke(1.5.dp.toPx(), join = StrokeJoin.Round)
                    val solid = Stroke(2.dp.toPx(), join = StrokeJoin.Round)
                    val dashed = Stroke(3.dp.toPx(), join = StrokeJoin.Round, pathEffect = dash)

                    onDrawBehind {
                        // Logger4000 bands first, so everything else sits on top.
                        for ((a, b) in bands) {
                            drawRect(LoggerOrange.copy(alpha = 0.12f), Offset(a, p.top), Size(b - a, p.bottom - p.top))
                        }
                        ticks.forEachIndexed { n, value ->
                            val gy = p.y(value, capacity)
                            drawLine(grid, Offset(p.left, gy), Offset(p.right, gy), 1f)
                            label(kwLabels[n], p.left - 4.dp.toPx(), gy - kwLabels[n].size.height / 2f, 1f)
                        }
                        // The POA scale has its own round values: tick marks, so no second set of gridlines.
                        for (q in 0..4) {
                            val gy = p.bottom - (p.bottom - p.top) * q / 4
                            drawLine(grid, Offset(p.right - 4.dp.toPx(), gy), Offset(p.right, gy), 1.dp.toPx())
                            label(poaLabels[q], p.right + 4.dp.toPx(), gy - poaLabels[q].size.height / 2f)
                        }
                        // Units sit above the top tick labels.
                        label(kwUnit, 0f, 0f)
                        label(poaUnit, size.width, 0f, 1f)
                        for ((slot, text) in times) label(text, p.x(slot), p.bottom + 4.dp.toPx(), 0.5f)

                        power.forEachIndexed { n, it -> drawPath(it.area, fills[n]) }
                        drawPath(poa.line, poa.color, style = thin)
                        for (dot in poa.dots) drawCircle(poa.color, thin.width, dot)
                        for (curve in power) {
                            drawPath(curve.line, curve.color, style = if (curve.dashed) dashed else solid)
                            for (dot in curve.dots) drawCircle(curve.color, solid.width, dot)
                        }
                        for (point in shortRuns) drawCircle(LoggerOrange, ring, point, style = ringLine)
                        // Every Logger4000 stretch is also marked on the time axis, however short.
                        for ((a, b) in bands) {
                            drawRect(LoggerOrange, Offset(a, p.bottom - 4.dp.toPx()), Size(maxOf(b - a, 4.dp.toPx()), 4.dp.toPx()))
                        }
                    }
                },
            )
            Canvas(Modifier.fillMaxSize()) {
                val i = picked.value?.takeIf { it in window && it in chart.time.indices } ?: return@Canvas
                val p = plot(size.width, size.height)
                drawLine(cross, Offset(p.x(i), p.top), Offset(p.x(i), p.bottom), 1.dp.toPx())
                chart.poaWm2.getOrNull(i)?.let { drawCircle(WarningAmber, 4.dp.toPx(), Offset(p.x(i), p.y(it, POA_TOP))) }
                chart.powerKw.getOrNull(i)?.let {
                    val color = if (chart.source.getOrNull(i) == 'l') LoggerOrange else VcomBlue
                    drawCircle(color, 5.dp.toPx(), Offset(p.x(i), p.y(it, capacity)))
                }
            }
        }
        // One scrolling row for the chips however often the source flapped, so they never squeeze the plot.
        if (wide) {
            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Legend(hasLogger(chart.plant))
                for (range in ranges) LoggerChip("Logger4000 $range")
            }
        } else {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Legend(hasLogger(chart.plant))
            }
            if (ranges.isNotEmpty()) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (range in ranges) LoggerChip("Logger4000 $range")
                }
            }
        }
    }
    }
}

/** Only Plant 1 has a Logger4000 behind VCOM; every other plant is VCOM only. */
fun hasLogger(plant: String) = plant == "plant1"

@Composable
private fun Legend(logger: Boolean) {
    LegendItem("VCOM", VcomBlue)
    if (logger) LegendItem("Logger4000", LoggerOrange, dashed = true)
    LegendItem("POA", poaColor, thin = true)
}

/** Says which source is missing and which one is shown; [since] is 'HH:MM' of the plant's today. */
fun loggerNotice(since: String?) =
    "No VCOM data" + (since?.let { " since $it today" } ?: "") + " · showing Logger4000 readings instead"

/** Black on the Logger4000 orange: orange text on a light surface would not be readable. */
@Composable
fun LoggerChip(text: String) {
    Surface(color = LoggerOrange, contentColor = Color.Black, shape = MaterialTheme.shapes.small) {
        Text(text, Modifier.padding(horizontal = 8.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"))
    }
}

const val CLOUDS_NOTICE = "Passing clouds · PR and below-median alerts are on hold"

/** A state that explains what is shown; not a warning. */
@Composable
fun NoteChip(text: String) {
    Surface(color = MaterialTheme.colorScheme.surfaceVariant, contentColor = MaterialTheme.colorScheme.onSurfaceVariant, shape = MaterialTheme.shapes.small) {
        Text(text, Modifier.padding(horizontal = 8.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
internal fun LegendItem(text: String, color: Color, dashed: Boolean = false, thin: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Canvas(Modifier.size(28.dp, 12.dp)) {
            if (dashed) drawRect(color.copy(alpha = 0.2f))
            drawLine(
                color, Offset(0f, size.height / 2), Offset(size.width, size.height / 2),
                (if (thin) 1.5.dp else if (dashed) 3.dp else 2.dp).toPx(),
                pathEffect = if (dashed) PathEffect.dashPathEffect(DASHES) else null,
            )
        }
        Text(text, Modifier.padding(start = 4.dp), style = MaterialTheme.typography.labelMedium)
    }
}

private fun dayLabel(iso: String, pattern: String): String = try {
    LocalDate.parse(iso).format(DateTimeFormatter.ofPattern(pattern, Locale.US))
} catch (e: DateTimeParseException) {
    iso
}

/** Round number at or above [v] (1, 2, 2.5 or 5 times a power of ten), for the axis top. */
internal fun niceCeil(v: Double): Double {
    if (v <= 0) return 1.0
    val base = 10.0.pow(floor(log10(v)))
    return base * listOf(1.0, 2.0, 2.5, 5.0, 10.0).first { it * base >= v }
}

@Composable
private fun EnergyReadout(days: List<EnergyDay>, picked: State<Int?>) {
    val day = picked.value?.let { days.getOrNull(it) }
    Readout(
        day?.let { "${dayLabel(it.date, "EEE d MMM")} · ${it.energyKwh?.let { v -> energy(v) } ?: "no data"}" },
        "Touch a day to read its energy",
    )
}

/** Daily energy. A day without a value is an empty dashed outline, never a zero bar. */
@Composable
fun EnergyBars(days: List<EnergyDay>, modifier: Modifier = Modifier) {
    val picked = rememberSaveable(days.firstOrNull()?.date, days.size) { mutableStateOf<Int?>(null) }
    val top = remember(days) { niceCeil(days.mapNotNull { it.energyKwh }.maxOrNull() ?: 0.0) }
    val summary = remember(days) {
        val known = days.mapNotNull { it.energyKwh }
        "Daily energy, ${days.size} days, total ${energy(known.takeIf { it.isNotEmpty() }?.sum())}. " +
            days.joinToString("; ") { "${dayLabel(it.date, "d MMMM")}: ${it.energyKwh?.let { v -> energy(v) } ?: "no data"}" }
    }
    val measurer = rememberTextMeasurer()
    val axis = MaterialTheme.typography.labelSmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant)
    val grid = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)
    val cross = MaterialTheme.colorScheme.onSurface
    val bar = MaterialTheme.colorScheme.primary
    val leftPx = with(LocalDensity.current) { measurer.measure(energy(top), axis).size.width + 6.dp.toPx() }
    val onScrub by rememberUpdatedState<(Float, Float) -> Unit> { x, width ->
        if (days.isNotEmpty()) picked.value = ((x - leftPx) / (width - leftPx) * days.size).toInt().coerceIn(0, days.size - 1)
    }

    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        EnergyReadout(days, picked)
        Spacer(
            Modifier.fillMaxWidth().weight(1f)
                .semantics { contentDescription = summary }
                .scrub(days.firstOrNull()?.date.orEmpty() + days.size) { x, width -> onScrub(x, width) }
                .drawWithCache {
                    val line = measurer.measure("0", axis).size.height
                    val upper = line / 2f
                    val bottom = size.height - line - 6.dp.toPx()
                    val yLabels = (0..2).map { measurer.measure(if (it == 0) "0" else energy(top * it / 2), axis) }
                    val slot = (size.width - leftPx) / days.size.coerceAtLeast(1)
                    val width = slot * 0.7f
                    val every = ceil(measurer.measure("28 Dec", axis).size.width * 1.5f / slot).toInt().coerceAtLeast(1)
                    // Counted from the newest day, so today is always labelled.
                    val xLabels = days.indices.filter { (days.size - 1 - it) % every == 0 }
                        .map { it to measurer.measure(dayLabel(days[it].date, "d MMM"), axis) }
                    fun left(n: Int) = leftPx + n * slot + (slot - width) / 2
                    val missing = PathEffect.dashPathEffect(floatArrayOf(6f, 6f))

                    onDrawBehind {
                        yLabels.forEachIndexed { q, text ->
                            val gy = bottom - (bottom - upper) * q / 2
                            drawLine(grid, Offset(leftPx, gy), Offset(size.width, gy))
                            label(text, leftPx - 4.dp.toPx(), gy - line / 2f, 1f)
                        }
                        val selected = picked.value
                        days.forEachIndexed { n, d ->
                            val v = d.energyKwh
                            if (v == null) {
                                drawRoundRect(
                                    if (n == selected) cross else NoDataGrey, Offset(left(n), upper), Size(width, bottom - upper),
                                    CornerRadius(3.dp.toPx()),
                                    style = Stroke((if (n == selected) 2.dp else 1.dp).toPx(), pathEffect = missing),
                                )
                            } else {
                                val h = (bottom - upper) * (v / top).toFloat().coerceIn(0f, 1f)
                                // With a day picked the others step back, so the picked bar itself stands out.
                                val color = if (selected == null || n == selected) bar else bar.copy(alpha = 0.35f)
                                drawRect(color, Offset(left(n), bottom - h), Size(width, h))
                            }
                        }
                        for ((n, text) in xLabels) label(text, left(n) + width / 2, bottom + 4.dp.toPx(), 0.5f)
                    }
                },
        )
    }
}
