package com.example.pvmonitor.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.example.pvmonitor.data.HeatmapResponse
import com.example.pvmonitor.logic.kw
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt

private const val POA_MAX = 1200.0

/** A reading with its unit: power the way the rest of the app writes it, everything else with one decimal at most. */
internal fun valueText(v: Double, unit: String): String =
    if (unit == "kW") kw(v) else String.format(Locale.US, if (abs(v) >= 100) "%,.0f %s" else "%.1f %s", v, unit)

/**
 * One line per inverter, worked out once per answer. [worst] says which side of the others is the bad one:
 * "low" (power, insulation), "high" (temperature) or "differs" (a limit that is not the one the others follow).
 */
internal class InverterLines(val ids: List<String>, val rows: List<List<Double?>>, val slots: Int, val worst: String = "low") {
    constructor(heat: HeatmapResponse) : this(heat.inverters.map { it.id }, heat.inverters.map { heat.kw[it.id].orEmpty() }, heat.time.size)

    /** The middle inverter at each time: what a healthy one is doing. */
    val median = List(slots) { s -> rows.mapNotNull { it.getOrNull(s) }.sorted().let { if (it.isEmpty()) null else it[it.size / 2] } }

    private val reported = rows.indices.filter { i -> rows[i].any { it != null } }

    /** How far inverter [i] sits on the bad side of the median, averaged over the times it reported. */
    private fun off(i: Int): Double = (0 until slots).mapNotNull { s ->
        val v = rows[i].getOrNull(s) ?: return@mapNotNull null
        val m = median[s] ?: return@mapNotNull null
        if (worst == "high") v - m else abs(v - m)
    }.average()

    /** The inverter to look at first, among those that reported at all; none when they all agree. */
    val outlier: Int? = when (worst) {
        "low" -> reported.minByOrNull { i -> rows[i].sumOf { it ?: 0.0 } } // least over the day: a silent hour counts
        else -> reported.maxByOrNull(::off)?.takeIf { off(it) > 0 }
    }
    val silent = rows.size - reported.size

    /** First and last time anybody has a value: the night before the first reading is not drawn. */
    val first = (0 until slots).firstOrNull { s -> rows.any { it.getOrNull(s) != null } } ?: 0
    val last = (0 until slots).lastOrNull { s -> rows.any { it.getOrNull(s) != null } } ?: 0

    /** Lowest and highest value between two slots; null when there is none. */
    fun range(from: Int, to: Int): Pair<Double, Double>? =
        rows.flatMap { r -> (from..to).mapNotNull { r.getOrNull(it) } }.let { if (it.isEmpty()) null else it.min() to it.max() }

    /** The inverter on the bad side at one time, with its value. */
    fun outlierAt(slot: Int): Pair<String, Double>? {
        val at = rows.indices.mapNotNull { i -> rows[i].getOrNull(slot)?.let { ids[i] to it } }
        val m = median.getOrNull(slot) ?: return null
        return when (worst) {
            "low" -> at.minByOrNull { it.second }
            "high" -> at.maxByOrNull { it.second }
            else -> at.maxByOrNull { abs(it.second - m) }?.takeIf { it.second != m }
        }
    }
}

private const val MIN_SLOTS = 6 // half an hour: the closest zoom

/**
 * The shown part [from]..[to] (fractions of the whole) after a pinch by [zoom] about [centre] and a move by [pan],
 * both as fractions of the width. Never narrower than [least], never outside 0..1.
 */
internal fun zoomed(from: Float, to: Float, zoom: Float, centre: Float, pan: Float, least: Float): Pair<Float, Float> {
    val span = ((to - from) / zoom).coerceIn(least.coerceAtMost(1f), 1f)
    val anchor = from + centre * (to - from) // what is under the fingers stays under them
    val start = (anchor - centre * span - pan * span).coerceIn(0f, 1f - span)
    return start to start + span
}

/** The value axis: from 0 unless every value sits in the top half, then from just under the lowest. */
internal class Axis(low: Double, high: Double, val log: Boolean) {
    val top: Double
    val bottom: Double

    init {
        if (log) {
            bottom = 10.0.pow(floor(log10(low.coerceAtLeast(1.0))))
            top = 10.0.pow(ceil(log10(high.coerceAtLeast(bottom * 10))))
        } else {
            val step = niceCeil(high) / 10 // 130 kW ends at 140, not at 200: the lines use the height
            top = (ceil(high / step) * step).coerceAtLeast(step)
            bottom = if (low < 0) -niceCeil(-low) else if (low >= top / 2) floor(low / step) * step else 0.0
        }
    }

    /** 0 at the bottom of the axis, 1 at the top. */
    fun at(v: Double): Float =
        (if (log) (log10(v.coerceAtLeast(bottom)) - log10(bottom)) / (log10(top) - log10(bottom)) else (v - bottom) / (top - bottom))
            .toFloat().coerceIn(0f, 1f)
}

/** Today's power of every inverter with irradiance, for the plant overview. */
@Composable
fun InverterChart(heat: HeatmapResponse, poa: List<Double?>?, modifier: Modifier = Modifier) {
    val lines = remember(heat) { InverterLines(heat) }
    val picked = remember(heat.date) { mutableStateOf<Int?>(null) }
    LinesChart(heat.date, heat.time, lines, "kW", picked.value, { picked.value = it }, modifier, poa = poa, what = "power")
}

/**
 * One thin line per inverter over the day: the median bold, the one on the bad side in red, [selected] in its own colour.
 * [key] restarts the draw-in animation (a new day or metric); [poa] and [reference] are optional lines to read against.
 * ponytail: plain values, so inverters of different sizes sit at different heights; divide by kwp if a plant mixes sizes.
 */
@OptIn(ExperimentalLayoutApi::class)
/** "TX1-04" and "1.4" both sit in cabin 1; an id without a separator is its own group. */
internal fun cabinOf(id: String): String = id.substringBefore('-').substringBefore('.').let { if (it.all(Char::isDigit)) "TX$it" else it }

/** For each inverter: the index of its cabin among the sorted cabins, and its place in the cabin from 0 to 1. */
internal fun cabinShades(ids: List<String>): List<Pair<Int, Float>> {
    val cabins = ids.map(::cabinOf).distinct().sorted()
    val members = ids.groupBy(::cabinOf).mapValues { it.value.sorted() }
    return ids.map { id ->
        val group = members.getValue(cabinOf(id))
        cabins.indexOf(cabinOf(id)) to if (group.size < 2) 0.5f else group.indexOf(id) / (group.size - 1f)
    }
}

@Composable
internal fun LinesChart(
    key: Any, time: List<String>, lines: InverterLines, unit: String, picked: Int?, onPick: (Int) -> Unit,
    modifier: Modifier = Modifier, poa: List<Double?>? = null, log: Boolean = false, reference: Double? = null,
    referenceLabel: String = "", selected: String? = null, what: String = "value",
) {
    if (lines.slots == 0 || lines.range(0, lines.slots - 1) == null) {
        Text("No values for this day")
        return
    }
    // What is shown of the time with values, as fractions of it: two fingers zoom and move it.
    var from by remember(key) { mutableStateOf(0f) }
    var to by remember(key) { mutableStateOf(1f) }
    val whole = (lines.last - lines.first).coerceAtLeast(1)
    val a = lines.first + from * whole  // the slot at the left edge
    val b = lines.first + to * whole    // and at the right one
    // The value axis follows what is on screen, so a zoomed-in hour uses the whole height too.
    val axis = remember(lines, log, reference, from, to) {
        val (low, high) = lines.range(floor(a).toInt(), ceil(b).toInt()) ?: lines.range(0, lines.slots - 1)!!
        Axis(minOf(low, reference ?: low), maxOf(high, reference ?: high), log)
    }
    val word = when (lines.worst) { "high" -> "highest"; "differs" -> "different"; else -> "lowest" }
    val slot = picked?.coerceIn(0, lines.slots - 1)
    val mine = selected?.let { lines.ids.indexOf(it) }?.takeIf { it >= 0 }
    Readout(
        slot?.let { s ->
            listOfNotNull(
                time[s],
                mine?.let { i -> lines.rows[i].getOrNull(s)?.let { "$selected ${valueText(it, unit)}" } },
                lines.median[s]?.let { "median ${valueText(it, unit)}" },
                lines.outlierAt(s)?.let { (id, v) -> "$word $id ${valueText(v, unit)}" },
                poa?.getOrNull(s)?.let { "${it.roundToInt()} W/m²" },
            ).joinToString(" · ")
        },
        if (to - from < 1f) "Touch to read a time" else "Touch to read a time · pinch to zoom",
    )

    // Hue names the cabin, shade the inverter; the median is the text colour so it reads over all of them.
    val groups = remember(lines) { cabinShades(lines.ids) }
    val cabins = remember(lines) { lines.ids.map(::cabinOf).distinct().sorted() }
    val hues = cabins.indices.map { seriesColor(it) }
    val mid = MaterialTheme.colorScheme.onSurface
    val bad = criticalTint
    val sun = warningTint
    val grid = MaterialTheme.colorScheme.outlineVariant
    val cross = MaterialTheme.colorScheme.onSurface
    val measurer = rememberTextMeasurer()
    val label = MaterialTheme.typography.labelSmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant, fontFeatureSettings = "tnum")
    val outlierId = lines.outlier?.let { lines.ids[it] }
    // Drawn in from the left once per day and metric; a 60 s refresh of the same one does not replay it.
    val reveal = remember(key) { Animatable(0f) }
    LaunchedEffect(key) { reveal.animateTo(1f, tween(Motion.DRAW)) }

    Canvas(
        modifier.fillMaxWidth().height(300.dp)
            .scrub(key) { x, width ->
                onPick((lines.first + (from + x / width * (to - from)) * whole).roundToInt().coerceIn(lines.first, lines.last))
            }
            .pointerInput(key) { // after scrub, so two fingers are taken here before a drag is read as a scrub
                awaitEachGesture {
                    do {
                        val event = awaitPointerEvent()
                        if (event.changes.count { it.pressed } >= 2) {
                            val (f, t) = zoomed(
                                from, to, event.calculateZoom(), event.calculateCentroid(useCurrent = false).x / size.width,
                                event.calculatePan().x / size.width, MIN_SLOTS / whole.toFloat(),
                            )
                            from = f
                            to = t
                            event.changes.forEach { it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            }
            .semantics {
                contentDescription = "${lines.ids.size} inverters, $what from ${valueText(axis.bottom, unit)} to ${valueText(axis.top, unit)}" +
                    (outlierId?.let { ", $word $it" } ?: "")
            },
    ) {
        val bottom = size.height - 4.dp.toPx() - measurer.measure("0", label).size.height
        val dx = size.width / (b - a)
        fun x(s: Int) = (s - a) * dx
        val shown = (floor(a).toInt() - 1).coerceAtLeast(0)..(ceil(b).toInt() + 1).coerceAtMost(lines.slots - 1)
        fun y(v: Double) = bottom * (1 - axis.at(v))
        fun path(values: List<Double?>, y: (Double) -> Float) = Path().apply {
            var pen = false // a missing value lifts the pen: gaps stay gaps
            for (s in shown) {
                val v = values.getOrNull(s)
                if (v == null) { pen = false; continue }
                if (pen) lineTo(x(s), y(v)) else moveTo(x(s), y(v))
                pen = true
            }
        }
        for (q in 0..4) drawLine(grid, Offset(0f, bottom * q / 4), Offset(size.width, bottom * q / 4))
        drawText(measurer.measure(valueText(axis.top, unit), label), topLeft = Offset(0f, 2.dp.toPx()))
        if (axis.bottom != 0.0) measurer.measure(valueText(axis.bottom, unit), label).let {
            drawText(it, topLeft = Offset(0f, bottom - it.size.height - 2.dp.toPx()))
        }
        var free = 0f
        val every = when { b - a > 72 -> 12; b - a > 30 -> 6; else -> 3 } // hours, half hours, quarters as there is room
        for (s in shown) {
            if (x(s) < 0 || x(s) > size.width || time[s].takeLast(2).toInt() % (every * 5) != 0) continue
            val text = measurer.measure(time[s], label)
            val left = (x(s) - text.size.width / 2f).coerceIn(0f, size.width - text.size.width)
            if (left < free) continue
            drawText(text, topLeft = Offset(left, size.height - text.size.height))
            free = left + text.size.width + 8.dp.toPx()
        }
        val dashes = PathEffect.dashPathEffect(floatArrayOf(10f, 8f))
        reference?.let { drawLine(cross, Offset(0f, y(it)), Offset(size.width, y(it)), 1.dp.toPx(), pathEffect = dashes) }
        clipRect(right = size.width * reveal.value, bottom = bottom + 2.dp.toPx()) {
            lines.rows.forEachIndexed { i, row ->
                val (cabin, part) = groups[i]
                // With one inverter chosen the others step back.
                drawPath(path(row, ::y), shade(hues[cabin], part).copy(alpha = if (mine == null) 0.8f else 0.25f), style = Stroke(1.2.dp.toPx()))
            }
            poa?.let { drawPath(path(it) { v -> bottom * (1 - (v / POA_MAX).toFloat().coerceIn(0f, 1f)) }, sun, style = Stroke(1.5.dp.toPx(), pathEffect = dashes)) }
            drawPath(path(lines.median, ::y), mid, style = Stroke(2.5.dp.toPx()))
            lines.outlier?.let { drawPath(path(lines.rows[it], ::y), bad, style = Stroke(2.dp.toPx())) }
            mine?.let { drawPath(path(lines.rows[it], ::y), shade(hues[groups[it].first], groups[it].second), style = Stroke(3.dp.toPx())) }
        }
        slot?.let { if (x(it) in 0f..size.width) drawLine(cross, Offset(x(it), 0f), Offset(x(it), bottom)) }
    }
    if (to - from < 1f) Text(
        "Show the whole day", Modifier.clip(MaterialTheme.shapes.small).clickable(role = Role.Button) { from = 0f; to = 1f }.padding(vertical = 8.dp),
        style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary,
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        cabins.forEachIndexed { i, name -> LegendItem(name, hues[i]) }
        LegendItem("Median", mid)
        outlierId?.let { LegendItem("${word.replaceFirstChar(Char::uppercase)}: $it", bad) }
        if (mine != null) LegendItem(selected.orEmpty(), shade(hues[groups[mine].first], groups[mine].second))
        if (poa != null) LegendItem("POA", sun, dashed = true)
        if (reference != null) LegendItem(referenceLabel, cross, dashed = true)
    }
    if (lines.silent > 0) Text(
        "${lines.silent} without data", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
