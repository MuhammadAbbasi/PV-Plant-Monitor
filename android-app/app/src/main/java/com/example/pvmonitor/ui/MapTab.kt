package com.example.pvmonitor.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.example.pvmonitor.data.Api
import com.example.pvmonitor.data.MapItem
import com.example.pvmonitor.data.PlantMap
import com.example.pvmonitor.logic.MapView
import com.example.pvmonitor.logic.centreX
import com.example.pvmonitor.logic.clock
import com.example.pvmonitor.logic.faults
import com.example.pvmonitor.logic.fit
import com.example.pvmonitor.logic.fitScale
import com.example.pvmonitor.logic.hit
import com.example.pvmonitor.logic.moved
import com.example.pvmonitor.logic.on
import com.example.pvmonitor.logic.plain
import com.example.pvmonitor.logic.severity

@Composable
private fun tint(severity: String): Color = when (severity) {
    "critical" -> criticalTint
    "warning" -> warningTint
    "ok" -> okTint
    else -> neutralTint
}

private fun word(severity: String) = when (severity) {
    "critical" -> "Critical"
    "warning" -> "Warning"
    "ok" -> "OK"
    else -> "No reading"
}

@Composable
private fun Dot(severity: String, modifier: Modifier = Modifier) {
    val color = tint(severity)
    Canvas(modifier.size(10.dp)) { drawCircle(color) }
}

/**
 * The plant from above. Only a fault carries colour, so the eye lands on it; pinch to zoom, drag to move,
 * tap anything to read it. The list under the map names every fault and jumps to it.
 */
@Composable
internal fun MapTab(api: Api, plantId: String) {
    val (polled, refresh) = rememberPolled("map:$plantId", intervalMs = 120_000) { api.map(plantId) }
    val map = held(polled)
    Column(Modifier.fillMaxSize()) {
        polled.error?.let { Box(Modifier.padding(16.dp)) { ErrorBanner(it, refresh) } }
        if (map == null) {
            Box(Modifier.padding(16.dp)) { NoValueYet(polled.error) }
            return@Column
        }
        var picked by rememberSaveable(plantId) { mutableStateOf<String?>(null) } // "i:" or "r:" and the id
        var view by remember(plantId) { mutableStateOf<MapView?>(null) }          // null: the whole plant
        var category by rememberSaveable(plantId) { mutableStateOf("") }          // "": everything, "e", "t"
        if (map.trackers) Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((c, name) in listOf("" to "All", "e" to "Production", "t" to "Trackers")) {
                val n = remember(map, c) { faults(map, c).size }
                FilterChip(selected = category == c, onClick = { category = c }, label = { Text(if (n > 0) "$name · $n" else name) })
            }
        }
        val item = picked?.let { key -> (if (key[0] == 'i') map.inverters else map.rows).firstOrNull { it.id == key.drop(2) } }
        fun keyOf(i: MapItem) = (if (i.w == 0.0) "i:" else "r:") + i.id

        var box by remember { mutableStateOf(IntSize.Zero) }
        val width = box.width.toFloat()
        val height = box.height.toFloat()
        Box(Modifier.weight(1f).fillMaxWidth().clipToBounds().onSizeChanged { box = it }) {
            if (box.width > 0 && box.height > 0) Plan(
                map, view ?: fit(map, width, height), item, category,
                Modifier.fillMaxSize()
                    .pointerInput(map.plant, width, height) {
                        detectTransformGestures { centroid, pan, zoom, _ ->
                            view = (view ?: fit(map, width, height)).moved(map, width, height, centroid.x, centroid.y, pan.x, pan.y, zoom)
                        }
                    }
                    .pointerInput(map, width, height) {
                        detectTapGestures { p ->
                            picked = hit(map, view ?: fit(map, width, height), width, height, p.x, p.y, 24.dp.toPx())?.let(::keyOf)
                        }
                    },
            )
            if (view != null) FilledTonalButton(onClick = { view = null }, Modifier.align(Alignment.TopEnd).padding(8.dp)) { Text("Whole plant") }
        }
        Surface(color = Color.Transparent) {
            Box(Modifier.fillMaxWidth().heightIn(max = 260.dp)) {
                if (item != null) Detail(item) { picked = null }
                else FaultList(map, category) { picked = keyOf(it); view = (view ?: fit(map, width, height)).on(it, map, width, height) }
            }
        }
    }
}

@Composable
private fun Plan(map: PlantMap, view: MapView, picked: MapItem?, category: String, modifier: Modifier) {
    val quiet = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.22f)
    val silent = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.09f)
    val warn = warningTint
    val crit = criticalTint
    val ring = MaterialTheme.colorScheme.primary
    val ink = MaterialTheme.colorScheme.onSurfaceVariant
    val ground = MaterialTheme.colorScheme.surface
    val measurer = rememberTextMeasurer()
    val label = MaterialTheme.typography.labelSmall.copy(color = ink)
    val count = faults(map, category).size
    Canvas(modifier.semantics { contentDescription = "Plant map, $count faults. The list below names them." }) {
        val close = view.scale > fitScale(map, size.width, size.height) * 4 // labels only once they have room
        fun colour(s: String) = when (s) { "critical" -> crit; "warning" -> warn; "ok" -> quiet; else -> silent }
        // Healthy first, faults on top and never thinner than 3 dp: a single bad row is seen from the whole-plant view.
        for (faulty in listOf(false, true)) for (r in map.rows) {
            val s = r.severity(category)
            if ((s == "critical" || s == "warning") != faulty) continue
            val w = (r.w * view.scale).toFloat().coerceAtLeast(if (faulty) 3.dp.toPx() else 1f)
            val x = view.x(r.centreX(), size.width) - w / 2
            drawRect(colour(s), Offset(x, view.y(r.y, size.height)), Size(w, (r.h * view.scale).toFloat().coerceAtLeast(1f)))
        }
        for (t in map.transformers) {
            val c = Offset(view.x(t.x, size.width), view.y(t.y, size.height))
            val half = 7.dp.toPx()
            drawRoundRect(ground, c - Offset(half, half), Size(half * 2, half * 2), CornerRadius(2.dp.toPx()))
            drawRoundRect(ink, c - Offset(half, half), Size(half * 2, half * 2), CornerRadius(2.dp.toPx()), style = Stroke(1.5.dp.toPx()))
            val text = measurer.measure(t.id, label)
            drawText(text, topLeft = c + Offset(-text.size.width / 2f, half + 2.dp.toPx()))
        }
        for (i in map.inverters) {
            val c = Offset(view.x(i.x, size.width), view.y(i.y, size.height))
            val s = if (category == "t") "ok" else i.s // inverters are only landmarks among the trackers
            val faulty = s == "critical" || s == "warning"
            val r = (if (faulty) 6.dp else 4.dp).toPx()
            drawCircle(ground, r + 1.dp.toPx(), c)
            if (s == "none") drawCircle(ink, r, c, style = Stroke(1.5.dp.toPx())) else drawCircle(if (faulty) colour(s) else ink, r, c)
            if (close) measurer.measure(i.t, label).let { drawText(it, topLeft = c + Offset(-it.size.width / 2f, -r - it.size.height - 2.dp.toPx())) }
        }
        picked?.let { p ->
            val pad = 4.dp.toPx()
            if (p.w == 0.0) {
                drawCircle(ring, 11.dp.toPx(), Offset(view.x(p.x, size.width), view.y(p.y, size.height)), style = Stroke(2.5.dp.toPx()))
            } else {
                val w = (p.w * view.scale).toFloat().coerceAtLeast(3.dp.toPx())
                drawRoundRect(
                    ring, Offset(view.x(p.centreX(), size.width) - w / 2 - pad, view.y(p.y, size.height) - pad),
                    Size(w + 2 * pad, (p.h * view.scale).toFloat() + 2 * pad), CornerRadius(pad), style = Stroke(2.5.dp.toPx()),
                )
            }
        }
    }
}

@Composable
private fun Detail(item: MapItem, onClose: () -> Unit) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Dot(item.s)
            Column(Modifier.weight(1f)) {
                Text(item.t, style = MaterialTheme.typography.titleMedium)
                Text(word(item.s), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            TextButton(onClick = onClose) { Text("Close") }
        }
        if (item.lines.isEmpty()) Text("No details for this one yet", color = MaterialTheme.colorScheme.onSurfaceVariant)
        for (line in item.lines) Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val faulty = line.s == "critical" || line.s == "warning"
            if (faulty) Dot(line.s, Modifier.padding(top = 5.dp))
            Text(plain(line.t), style = MaterialTheme.typography.bodyMedium.copy(fontFeatureSettings = "tnum"))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FaultList(map: PlantMap, category: String, onPick: (MapItem) -> Unit) {
    val all = remember(map, category) { faults(map, category) }
    val critical = all.count { it.severity(category) == "critical" }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    LazyColumn(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        item {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    if (all.isEmpty()) "No faults on the map" else "$critical critical · ${all.size - critical} warnings",
                    style = MaterialTheme.typography.titleSmall,
                )
                clock(map.updated)?.let { Text("Read $it", style = MaterialTheme.typography.labelMedium, color = muted) }
            }
            if (all.isEmpty()) Text("Tap a tracker, table or inverter to read it.", Modifier.padding(top = 4.dp), color = muted)
        }
        items(all, key = { (if (it.w == 0.0) "i:" else "r:") + it.id }) { f ->
            Row(
                Modifier.fillMaxWidth().clickable(onClickLabel = "Show ${f.t} on the map") { onPick(f) }.padding(vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val s = f.severity(category)
                Dot(s)
                Text(f.t, style = MaterialTheme.typography.bodyMedium)
                Text(
                    plain(f.lines.firstOrNull { it.s == s && (category.isEmpty() || it.c == category) }?.t.orEmpty()), Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall, color = muted, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
