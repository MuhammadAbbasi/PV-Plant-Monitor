package com.example.pvmonitor.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.example.pvmonitor.data.HeatmapResponse
import com.example.pvmonitor.logic.kw
import kotlin.math.roundToInt

private const val POA_MAX = 1200.0

/** What the inverter graph draws, worked out once per answer. */
internal class InverterLines(heat: HeatmapResponse) {
    val ids = heat.inverters.map { it.id }
    val rows = ids.map { heat.kw[it].orEmpty() }
    val slots = heat.time.size

    /** The middle inverter at each time: what a healthy one is doing. */
    val median = List(slots) { s -> rows.mapNotNull { it.getOrNull(s) }.sorted().let { if (it.isEmpty()) null else it[it.size / 2] } }

    /** The inverter that produced least today, among those that reported at all. */
    val lowest = rows.indices.filter { i -> rows[i].any { it != null } }.minByOrNull { i -> rows[i].sumOf { it ?: 0.0 } }
    val silent = rows.count { row -> row.all { it == null } }
    val top = rows.flatten().filterNotNull().maxOrNull()?.takeIf { it > 0 }?.let(::niceCeil)

    /** The weakest inverter at one time, with its power. */
    fun lowestAt(slot: Int): Pair<String, Double>? =
        rows.indices.mapNotNull { i -> rows[i].getOrNull(slot)?.let { ids[i] to it } }.minByOrNull { it.second }
}

/**
 * One line per inverter over the day, with irradiance: an inverter that falls behind the others stands out.
 * [poa] has one value per slot of [heat]; null when the day's irradiance is not loaded.
 * ponytail: plain kW, so inverters of different sizes sit at different heights; divide by kwp if a plant mixes sizes.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun InverterChart(heat: HeatmapResponse, poa: List<Double?>?, modifier: Modifier = Modifier) {
    val lines = remember(heat) { InverterLines(heat) }
    val top = lines.top
    if (top == null) {
        Text("No inverter power for this day")
        return
    }
    var picked by remember(heat.date) { mutableStateOf<Int?>(null) }
    val slot = picked?.coerceIn(0, lines.slots - 1)
    Readout(
        slot?.let { s ->
            listOfNotNull(
                heat.time[s],
                lines.median[s]?.let { "median ${kw(it)}" },
                lines.lowestAt(s)?.let { (id, v) -> "lowest $id ${kw(v)}" },
                poa?.getOrNull(s)?.let { "${it.roundToInt()} W/m²" },
            ).joinToString(" · ")
        },
        "Touch the graph to read a time",
    )

    val all = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f)
    val mid = MaterialTheme.colorScheme.primary
    val low = criticalTint
    val sun = warningTint
    val grid = MaterialTheme.colorScheme.outlineVariant
    val cross = MaterialTheme.colorScheme.onSurface
    val measurer = rememberTextMeasurer()
    val axis = MaterialTheme.typography.labelSmall.copy(color = MaterialTheme.colorScheme.onSurfaceVariant, fontFeatureSettings = "tnum")
    val lowestId = lines.lowest?.let { lines.ids[it] }
    // Drawn in from the left once per day shown; a 60 s refresh of the same day does not replay it.
    val reveal = remember(heat.date) { Animatable(0f) }
    LaunchedEffect(heat.date) { reveal.animateTo(1f, tween(900)) }

    Canvas(
        modifier.fillMaxWidth().height(220.dp)
            .scrub(heat) { x, width -> picked = (x / width * (lines.slots - 1)).roundToInt() }
            .semantics {
                contentDescription = "Power of ${lines.ids.size} inverters today, scale 0 to ${kw(top)}" +
                    (lowestId?.let { ", lowest producer $it" } ?: "")
            },
    ) {
        val bottom = size.height - 4.dp.toPx() - measurer.measure("0", axis).size.height
        val dx = if (lines.slots > 1) size.width / (lines.slots - 1) else 0f
        fun y(v: Double, max: Double) = bottom * (1 - (v / max).toFloat().coerceIn(0f, 1f))
        fun path(values: List<Double?>, max: Double) = Path().apply {
            var pen = false // a missing value lifts the pen: gaps stay gaps
            for (s in 0 until lines.slots) {
                val v = values.getOrNull(s)
                if (v == null) { pen = false; continue }
                if (pen) lineTo(s * dx, y(v, max)) else moveTo(s * dx, y(v, max))
                pen = true
            }
        }
        for (q in 0..4) drawLine(grid, Offset(0f, bottom * q / 4), Offset(size.width, bottom * q / 4))
        drawText(measurer.measure(kw(top), axis), topLeft = Offset(0f, 2.dp.toPx()))
        var free = 0f
        for (s in 0 until lines.slots) {
            if (!heat.time[s].endsWith(":00")) continue
            val text = measurer.measure(heat.time[s], axis)
            val left = (s * dx - text.size.width / 2f).coerceIn(0f, size.width - text.size.width)
            if (left < free) continue
            drawText(text, topLeft = Offset(left, size.height - text.size.height))
            free = left + text.size.width + 8.dp.toPx()
        }
        clipRect(right = size.width * reveal.value) {
            for (row in lines.rows) drawPath(path(row, top), all, style = Stroke(1.dp.toPx()))
            poa?.let { drawPath(path(it, POA_MAX), sun, style = Stroke(1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f)))) }
            drawPath(path(lines.median, top), mid, style = Stroke(2.5.dp.toPx()))
            lines.lowest?.let { drawPath(path(lines.rows[it], top), low, style = Stroke(2.dp.toPx())) }
        }
        slot?.let { drawLine(cross, Offset(it * dx, 0f), Offset(it * dx, bottom)) }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        LegendItem("Each inverter", all, thin = true)
        LegendItem("Median", mid)
        lowestId?.let { LegendItem("Lowest today: $it", low) }
        if (poa != null) LegendItem("POA", sun, dashed = true)
    }
    if (lines.silent > 0) Text(
        "${lines.silent} without data", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
