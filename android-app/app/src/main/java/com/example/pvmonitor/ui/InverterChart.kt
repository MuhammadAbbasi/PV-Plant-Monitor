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
import androidx.compose.runtime.remember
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
    private val all = rows.flatten().filterNotNull()
    val low = all.minOrNull()
    val high = all.maxOrNull()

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

/** The value axis: from 0 unless every value sits in the top half, then from just under the lowest. */
internal class Axis(low: Double, high: Double, val log: Boolean) {
    val top: Double
    val bottom: Double

    init {
        if (log) {
            bottom = 10.0.pow(floor(log10(low.coerceAtLeast(1.0))))
            top = 10.0.pow(ceil(log10(high.coerceAtLeast(bottom * 10))))
        } else {
            top = niceCeil(high)
            val step = top / 10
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
    val picked = remember(heat.date) { androidx.compose.runtime.mutableStateOf<Int?>(null) }
    LinesChart(heat.date, heat.time, lines, "kW", picked.value, { picked.value = it }, modifier, poa = poa, what = "power")
}

/**
 * One thin line per inverter over the day: the median bold, the one on the bad side in red, [selected] in its own colour.
 * [key] restarts the draw-in animation (a new day or metric); [poa] and [reference] are optional lines to read against.
 * ponytail: plain values, so inverters of different sizes sit at different heights; divide by kwp if a plant mixes sizes.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LinesChart(
    key: Any, time: List<String>, lines: InverterLines, unit: String, picked: Int?, onPick: (Int) -> Unit,
    modifier: Modifier = Modifier, poa: List<Double?>? = null, log: Boolean = false, reference: Double? = null,
    referenceLabel: String = "", selected: String? = null, what: String = "value",
) {
    val low = lines.low
    val high = lines.high
    if (low == null || high == null || lines.slots == 0) {
        Text("No values for this day")
        return
    }
    val axis = remember(lines, log, reference) {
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
        "Touch the graph to read a time",
    )

    val all = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
    val mid = MaterialTheme.colorScheme.primary
    val bad = criticalTint
    val sun = warningTint
    val own = MaterialTheme.colorScheme.tertiary
    val grid = MaterialTheme.colorScheme.outlineVariant
    val cross = MaterialTheme.colorScheme.onSurface
    val measurer = rememberTextMeasurer()
    val label = MaterialTheme.typography.labelSmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant, fontFeatureSettings = "tnum")
    val outlierId = lines.outlier?.let { lines.ids[it] }
    // Drawn in from the left once per day and metric; a 60 s refresh of the same one does not replay it.
    val reveal = remember(key) { Animatable(0f) }
    LaunchedEffect(key) { reveal.animateTo(1f, tween(900)) }

    Canvas(
        modifier.fillMaxWidth().height(220.dp)
            .scrub(key) { x, width -> onPick((x / width * (lines.slots - 1)).roundToInt()) }
            .semantics {
                contentDescription = "${lines.ids.size} inverters, $what from ${valueText(axis.bottom, unit)} to ${valueText(axis.top, unit)}" +
                    (outlierId?.let { ", $word $it" } ?: "")
            },
    ) {
        val bottom = size.height - 4.dp.toPx() - measurer.measure("0", label).size.height
        val dx = if (lines.slots > 1) size.width / (lines.slots - 1) else 0f
        fun y(v: Double) = bottom * (1 - axis.at(v))
        fun path(values: List<Double?>, y: (Double) -> Float) = Path().apply {
            var pen = false // a missing value lifts the pen: gaps stay gaps
            for (s in 0 until lines.slots) {
                val v = values.getOrNull(s)
                if (v == null) { pen = false; continue }
                if (pen) lineTo(s * dx, y(v)) else moveTo(s * dx, y(v))
                pen = true
            }
        }
        for (q in 0..4) drawLine(grid, Offset(0f, bottom * q / 4), Offset(size.width, bottom * q / 4))
        drawText(measurer.measure(valueText(axis.top, unit), label), topLeft = Offset(0f, 2.dp.toPx()))
        if (axis.bottom != 0.0) measurer.measure(valueText(axis.bottom, unit), label).let {
            drawText(it, topLeft = Offset(0f, bottom - it.size.height - 2.dp.toPx()))
        }
        var free = 0f
        for (s in 0 until lines.slots) {
            if (!time[s].endsWith(":00")) continue
            val text = measurer.measure(time[s], label)
            val left = (s * dx - text.size.width / 2f).coerceIn(0f, size.width - text.size.width)
            if (left < free) continue
            drawText(text, topLeft = Offset(left, size.height - text.size.height))
            free = left + text.size.width + 8.dp.toPx()
        }
        val dashes = PathEffect.dashPathEffect(floatArrayOf(10f, 8f))
        reference?.let { drawLine(cross, Offset(0f, y(it)), Offset(size.width, y(it)), 1.dp.toPx(), pathEffect = dashes) }
        clipRect(right = size.width * reveal.value) {
            for (row in lines.rows) drawPath(path(row, ::y), all, style = Stroke(1.dp.toPx()))
            poa?.let { drawPath(path(it) { v -> bottom * (1 - (v / POA_MAX).toFloat().coerceIn(0f, 1f)) }, sun, style = Stroke(1.5.dp.toPx(), pathEffect = dashes)) }
            drawPath(path(lines.median, ::y), mid, style = Stroke(2.5.dp.toPx()))
            lines.outlier?.let { drawPath(path(lines.rows[it], ::y), bad, style = Stroke(2.dp.toPx())) }
            mine?.let { drawPath(path(lines.rows[it], ::y), own, style = Stroke(2.5.dp.toPx())) }
        }
        slot?.let { drawLine(cross, Offset(it * dx, 0f), Offset(it * dx, bottom)) }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        LegendItem("Each inverter", all, thin = true)
        LegendItem("Median", mid)
        outlierId?.let { LegendItem("${word.replaceFirstChar(Char::uppercase)}: $it", bad) }
        if (mine != null) LegendItem(selected.orEmpty(), own)
        if (poa != null) LegendItem("POA", sun, dashed = true)
        if (reference != null) LegendItem(referenceLabel, cross, dashed = true)
    }
    if (lines.silent > 0) Text(
        "${lines.silent} without data", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
