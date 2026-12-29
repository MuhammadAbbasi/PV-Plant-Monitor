package com.example.pvmonitor.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.example.pvmonitor.data.Api
import com.example.pvmonitor.data.Plant
import com.example.pvmonitor.data.SensorSeries
import com.example.pvmonitor.logic.latestValue
import java.time.LocalDate
import java.util.Locale

private fun reading(v: Double, unit: String) = String.format(Locale.US, if (unit == "W/m²") "%.0f" else "%.1f", v)

@Composable
internal fun SensorsTab(
    api: Api,
    plantId: String,
    date: LocalDate,
    today: LocalDate,
    plant: Plant?,
    plantsFailed: Boolean,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
) {
    val (sensors, refresh) = rememberPolled("sensors:$plantId:$date") { api.sensors(plantId, date.toString()) }
    val data = held(sensors)
    val current = date == today
    val dim = sensors.value == null || sensors.error != null || (current && (plantsFailed || plant?.state == "stale"))

    ScreenList(sensors.loading, refresh, spacing = 8.dp) {
        sensors.error?.let { item { ErrorBanner(it, refresh) } }
        item { DateArrows(date, today, onPrevious, onNext) }
        if (data == null) {
            item { NoValueYet(sensors.error) }
            return@ScreenList
        }
        if (data.series.isEmpty()) item { Text("No sensor data for this day") }
        items(data.series.size) { SensorCard(data.series[it], data.time, dim, seriesColor(it)) }
    }
}

@Composable
private fun SensorCard(series: SensorSeries, time: List<String>, old: Boolean, color: Color) {
    val latest = remember(series) { latestValue(series.values) }
    val range = remember(series) { series.values.filterNotNull().let { if (it.isEmpty()) null else it.min() to it.max() } }
    val muted = mutedOn(old)
    PlainCard(Modifier.alpha(if (old) OLD_ALPHA else 1f).semantics(mergeDescendants = true) {}, spacing = 4.dp) {
        Text(series.name, style = MaterialTheme.typography.titleSmall)
        Measure(latest?.let { "${reading(it.second, series.unit)} ${series.unit}" } ?: "—", MaterialTheme.typography.displaySmall, dimmed = old)
        if (latest == null || range == null) {
            Text("No values this day", style = MaterialTheme.typography.bodySmall, color = muted)
            return@PlainCard
        }
        Text(
            "At ${time.getOrNull(latest.first) ?: "—"} · min ${reading(range.first, series.unit)} · max ${reading(range.second, series.unit)}",
            style = MaterialTheme.typography.bodySmall, color = muted,
        )
        Curve(series.values, range.first, range.second, color, Modifier.fillMaxWidth().height(64.dp))
    }
}

/** The whole day across the width; a missing value is a gap. */
@Composable
private fun Curve(values: List<Double?>, low: Double, high: Double, color: Color, modifier: Modifier) {
    val base = MaterialTheme.colorScheme.outlineVariant
    Canvas(modifier.semantics { contentDescription = "Curve of the day" }) {
        val inset = 2.dp.toPx()
        val step = size.width / (values.size - 1).coerceAtLeast(1)
        val span = (high - low).takeIf { it > 0 } ?: 1.0
        fun y(v: Double) = size.height - inset - (size.height - 2 * inset) * ((v - low) / span).toFloat()
        drawLine(base, Offset(0f, size.height), Offset(size.width, size.height))
        val path = Path()
        values.forEachIndexed { i, v ->
            if (v == null) return@forEachIndexed
            if (values.getOrNull(i - 1) == null) {
                path.moveTo(i * step, y(v))
                if (values.getOrNull(i + 1) == null) drawCircle(color, inset, Offset(i * step, y(v)))
            } else {
                path.lineTo(i * step, y(v))
            }
        }
        drawPath(path, color, style = Stroke(inset))
    }
}
