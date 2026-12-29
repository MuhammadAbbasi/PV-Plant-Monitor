package com.example.pvmonitor.ui

import android.graphics.Bitmap
import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.example.pvmonitor.data.HeatmapResponse
import com.example.pvmonitor.logic.Cell
import com.example.pvmonitor.logic.Palette
import com.example.pvmonitor.logic.Source
import com.example.pvmonitor.logic.cellAt
import com.example.pvmonitor.logic.edgeSpeed
import com.example.pvmonitor.logic.findCell
import com.example.pvmonitor.logic.heatmapPixels
import com.example.pvmonitor.logic.isHole
import com.example.pvmonitor.logic.meanPower
import com.example.pvmonitor.logic.rowOrder
import com.example.pvmonitor.logic.slotMix
import com.example.pvmonitor.logic.sourceChar
import com.example.pvmonitor.logic.viridis
import java.util.Locale
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Data from the portal, on graphs: an indigo that reads on light and on dark cards (3:1 or better). */
internal val SourceBlue = Color(0xFF4F6BE8)

private const val SELECT_AFTER_MS = 100L // long enough for the second finger of a pinch to land
private const val SCROLL_AFTER_MS = 500L // a tap next to an edge must not scroll
private val EDGE_ZONE = 32.dp
private val EDGE_SPEED = 480.dp // per second, with the finger on the edge or past it

internal fun noDataFill(dark: Boolean) = if (dark) Color(0xFF4A4A4A) else Color(0xFFDADADA)
private fun hatchInk(dark: Boolean) = if (dark) Color(0xFFA0A0A0) else Color(0xFF7A7A7A)

/** Diagonal lines, tiled: one brush hatches any number of cells. */
@Composable
internal fun rememberHatch(dark: Boolean): Brush {
    val density = LocalDensity.current
    return remember(dark, density) {
        val side = with(density) { 5.dp.roundToPx() }
        val s = side.toFloat()
        val bitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = hatchInk(dark).toArgb()
            strokeWidth = with(density) { 1.dp.toPx() }
        }
        val canvas = android.graphics.Canvas(bitmap)
        // The middle line and the two corners that continue it in the neighbouring tiles.
        for (shift in listOf(-s, 0f, s)) canvas.drawLine(shift, s, shift + s, 0f, paint)
        ShaderBrush(ImageShader(bitmap.asImageBitmap(), TileMode.Repeated, TileMode.Repeated))
    }
}

private class Hole(val row: Int, val from: Int, val to: Int)

/** Everything that depends on the data only, so that scrolling and zooming never recompute a colour. */
private class Grid(
    val order: List<Int>, val cells: ImageBitmap, val strip: ImageBitmap, val holes: List<Hole>,
    /** Rows where the next transformer starts, and the same with both ends; empty breaks when sorted. */
    val breaks: List<Int>, val starts: List<Int>,
)

private fun image(pixels: IntArray, width: Int, height: Int) =
    Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888).asImageBitmap()

private fun grid(data: HeatmapResponse, showSource: Boolean, worstFirst: Boolean, hole: Int): Grid {
    val cols = data.time.size
    val order = rowOrder(data, worstFirst)
    val palette = Palette(SourceBlue.toArgb(), LoggerOrange.toArgb(), NoDataGrey.toArgb(), hole)
    // Two pixels tall: a mixed slot is blue on top and orange below.
    val strip = IntArray(cols * 2)
    for (slot in 0 until cols) {
        val mix = slotMix(data.inverters.indices.map { sourceChar(data, it, slot) })
        val (top, bottom) = when (mix) {
            Source.VCOM -> palette.vcom to palette.vcom
            Source.LOGGER -> palette.logger to palette.logger
            Source.NONE -> palette.none to palette.none
            null -> palette.vcom to palette.logger
        }
        strip[slot] = top
        strip[cols + slot] = bottom
    }
    val holes = mutableListOf<Hole>()
    order.forEachIndexed { row, inverter ->
        var from = -1
        for (slot in 0..cols) {
            val empty = slot < cols && isHole(data, inverter, slot, showSource)
            if (empty && from < 0) from = slot
            if (!empty && from >= 0) {
                holes += Hole(row, from, slot)
                from = -1
            }
        }
    }
    fun group(row: Int) = data.inverters[order[row]].id.substringBefore('-')
    val breaks = if (worstFirst) emptyList() else (1 until order.size).filter { group(it) != group(it - 1) }
    return Grid(
        order, image(heatmapPixels(data, order, showSource, palette), cols, order.size), image(strip, cols, 2), holes,
        breaks, listOf(0) + breaks + order.size,
    )
}

/** What a screen reader gets instead of the picture. */
private fun summary(data: HeatmapResponse): String {
    val worst = rowOrder(data, true).take(3).joinToString { i ->
        val mean = meanPower(data, i)?.let { String.format(Locale.US, "%.2f kW per kWp", it) } ?: "no data"
        "${data.inverters[i].id} $mean"
    }
    val missing = data.inverters.indices.sumOf { i -> data.time.indices.count { isHole(data, i, it, false) } }
    return "Inverter heatmap for ${data.date}: ${data.inverters.size} inverters, " +
        "${data.time.firstOrNull()} to ${data.time.lastOrNull()}. Worst ranked, with their mean specific power: $worst. $missing cells without data."
}

/** Scroll, zoom and the row order they belong to. */
private class View(x: Float = 0f, y: Float = 0f, zoom: Float = 0f, var sorted: Boolean) {
    var x by mutableFloatStateOf(x)
    var y by mutableFloatStateOf(y)
    var zoom by mutableFloatStateOf(zoom) // column width in px; 0 = fit the day to the width

    companion object {
        val Saver = listSaver<View, Any>(
            save = { listOf(it.x, it.y, it.zoom, it.sorted) },
            restore = { View(it[0] as Float, it[1] as Float, it[2] as Float, it[3] as Boolean) },
        )
    }
}

/**
 * Inverters (rows) by 5-minute slots (columns), coloured by specific power. Give it a height. Up to 160 dp it is a
 * preview: the whole day and plant fitted in, no labels and no gestures. Taller, it scrolls under fixed labels: one
 * finger writes [selection] (plant, date, inverter id, time), two fingers move and zoom.
 */
@Composable
fun Heatmap(
    data: HeatmapResponse,
    showSource: Boolean,
    sortWorstFirst: Boolean,
    modifier: Modifier = Modifier,
    selection: MutableState<List<String>?>? = null,
    /** Every row in the height given, with nothing to scroll down to; thin rows are labelled by transformer. */
    fitRows: Boolean = false,
) {
    val cols = data.time.size
    val rows = data.inverters.size
    if (cols == 0 || rows == 0) return
    val dark = isSystemInDarkTheme()
    val hole = noDataFill(dark)
    val grid = remember(data, showSource, sortWorstFirst, dark) { grid(data, showSource, sortWorstFirst, hole.toArgb()) }
    val description = remember(data) { summary(data) }
    val hatch = rememberHatch(dark)
    val colors = MaterialTheme.colorScheme
    val gap = colors.surface
    val band = colors.surfaceContainerHighest
    val measurer = rememberTextMeasurer()
    val style = MaterialTheme.typography.labelSmall.copy(color = colors.onSurface, fontFeatureSettings = "tnum")
    val names = remember(data, style, measurer) { data.inverters.map { measurer.measure(it.id, style) } }
    val groups = remember(data, style, measurer) {
        data.inverters.map { it.id.substringBefore('-') }.distinct().associateWith { measurer.measure(it, style) }
    }
    // Slot, minutes since midnight and text of every half hour; how many are drawn depends on the zoom.
    val times = remember(data, style, measurer) {
        data.time.mapIndexedNotNull { slot, t ->
            val minute = (t.take(2).toIntOrNull() ?: 0) * 60 + (t.takeLast(2).toIntOrNull() ?: 0)
            if (minute % 30 != 0) null else Triple(slot, minute, measurer.measure(t, style))
        }
    }
    // The selected cell and its time label. Read while drawing only, so a drag recomposes nothing here.
    val mark = remember(data, grid, selection, style, measurer) {
        derivedStateOf {
            findCell(data, grid.order, selection?.value)?.let { it to measurer.measure(data.time[it.slot], style) }
        }
    }
    val view = rememberSaveable(saver = View.Saver) { View(sorted = sortWorstFirst) }
    if (view.sorted != sortWorstFirst) { // a new order is read from its top
        view.sorted = sortWorstFirst
        view.y = 0f
    }

    BoxWithConstraints(modifier.semantics { contentDescription = description }) {
        val compact = maxHeight <= 160.dp
        val d = LocalDensity.current
        val width = constraints.maxWidth.toFloat()
        val height = constraints.maxHeight.toFloat()
        val stripHeight = with(d) { 6.dp.toPx() }
        val pad = with(d) { 2.dp.toPx() }
        val textHeight = names.first().size.height.toFloat()
        val top = stripHeight + pad + if (compact) 0f else textHeight + pad
        val viewHeight = (height - top).coerceAtLeast(1f)
        val rowHeight = if (compact || fitRows) viewHeight / rows else with(d) {
            // Few rows grow into the free height; many keep a readable minimum and scroll.
            (viewHeight / rows).coerceIn(max(18.dp.toPx(), textHeight + pad), max(28.dp.toPx(), textHeight + pad))
        }
        // Rows too thin for a name each: one name per transformer, where the transformers are together and tall enough.
        val thin = !compact && rowHeight < textHeight
        val grouped = thin && grid.breaks.isNotEmpty() &&
            (0 until grid.starts.size - 1).all { (grid.starts[it + 1] - grid.starts[it]) * rowHeight >= textHeight }
        val left = when {
            compact || (thin && !grouped) -> 0f
            thin -> groups.values.maxOf { it.size.width } + with(d) { 8.dp.toPx() }
            else -> names.maxOf { it.size.width } + with(d) { 8.dp.toPx() }
        }
        val viewWidth = (width - left).coerceAtLeast(1f)
        // The whole day always fits: zooming out stops there, however thin that makes a column.
        val narrow = min(with(d) { 3.dp.toPx() }, viewWidth / cols)
        val wide = with(d) { 24.dp.toPx() }
        fun colWidth() = if (compact) viewWidth / cols
        else (if (view.zoom > 0f) view.zoom else viewWidth / cols).coerceIn(narrow, wide)
        fun maxX() = (cols * colWidth() - viewWidth).coerceAtLeast(0f)
        fun maxY() = (rows * rowHeight - viewHeight).coerceAtLeast(0f)

        fun inGrid(p: Offset) = cellAt(
            p.x, p.y, left, top, view.x.coerceIn(0f, maxX()), view.y.coerceIn(0f, maxY()),
            colWidth(), rowHeight, cols, rows,
        ) != null
        // Held as state so that a refresh in the middle of a drag does not restart the gesture.
        val startsOnGrid by rememberUpdatedState<(Offset) -> Boolean> { inGrid(it) }
        val pick by rememberUpdatedState<(Offset) -> Unit> { p ->
            val x = view.x.coerceIn(0f, maxX())
            val y = view.y.coerceIn(0f, maxY())
            // A finger that has left the grid keeps selecting along its edge.
            val cell = cellAt(
                p.x.coerceIn(left, left + min(viewWidth, cols * colWidth() - x) - 1),
                p.y.coerceIn(top, top + min(viewHeight, rows * rowHeight - y) - 1),
                left, top, x, y, colWidth(), rowHeight, cols, rows,
            )
            if (cell != null) {
                selection?.value = listOf(data.plant, data.date, data.inverters[grid.order[cell.row]].id, data.time[cell.slot])
            }
        }
        val edgeScroll by rememberUpdatedState<(Offset, Float) -> Unit> { p, seconds ->
            val zone = with(d) { EDGE_ZONE.toPx() }
            val step = with(d) { EDGE_SPEED.toPx() } * seconds
            view.x = (view.x.coerceIn(0f, maxX()) + edgeSpeed(p.x, left, width, zone) * step).coerceIn(0f, maxX())
            view.y = (view.y.coerceIn(0f, maxY()) + edgeSpeed(p.y, top, height, zone) * step).coerceIn(0f, maxY())
        }
        val gestures = if (compact) Modifier else Modifier
            // Two fingers are taken before anything else sees them; one finger scrubs.
            .pointerInput(cols, width, left) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.changes.count { it.pressed } >= 2) {
                            val old = colWidth()
                            val new = (old * event.calculateZoom()).coerceIn(narrow, wide)
                            val anchor = event.calculateCentroid(useCurrent = false).x - left
                            val pan = event.calculatePan() // ponytail: no fling; add a velocity tracker if a long day feels slow to cross
                            val x = (view.x.coerceIn(0f, maxX()) + anchor) * (new / old) - anchor - pan.x
                            view.zoom = new
                            view.x = x.coerceIn(0f, maxX())
                            view.y = (view.y.coerceIn(0f, maxY()) - pan.y).coerceIn(0f, maxY())
                            event.changes.forEach { it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            }
            // A drag that starts on the labels is left to the page (it scrolls on a landscape phone).
            .pointerInput(Unit) {
                coroutineScope {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        if (!startsOnGrid(down.position)) return@awaitEachGesture
                        down.consume()
                        var at = down.position
                        var dragged = false
                        // Frame driven: a finger resting at an edge sends no events.
                        val follow = launch {
                            delay(SELECT_AFTER_MS)
                            pick(at)
                            val start = withFrameNanos { it }
                            var last = start
                            while (true) {
                                val now = withFrameNanos { it }
                                if (dragged || now - start > SCROLL_AFTER_MS * 1_000_000) {
                                    edgeScroll(at, (now - last) / 1e9f)
                                    pick(at)
                                }
                                last = now
                            }
                        }
                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                // A second finger: this was a pinch, and stays one until all are lifted.
                                if (event.changes.count { it.pressed } >= 2) break
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (change.isConsumed) break
                                at = change.position
                                if ((at - down.position).getDistance() > viewConfiguration.touchSlop) dragged = true
                                if (dragged || !change.pressed) pick(at)
                                change.consume()
                                if (!change.pressed) break
                            }
                        } finally {
                            follow.cancel()
                        }
                    }
                }
            }

        val outline = remember(d) { with(d) { Stroke(2.dp.toPx()) } }
        val hairline = remember(d) { with(d) { Stroke(4.dp.toPx()) } }

        // Scroll, zoom and selection are read only here, so they redraw this canvas and recompose nothing.
        Canvas(Modifier.fillMaxSize().then(gestures)) {
            val col = colWidth()
            val x = view.x.coerceIn(0f, maxX())
            val y = view.y.coerceIn(0f, maxY())
            val contentWidth = cols * col
            val contentHeight = rows * rowHeight
            val firstSlot = (x / col).toInt()
            val lastSlot = ((x + viewWidth) / col).toInt().coerceAtMost(cols - 1)
            val firstRow = (y / rowHeight).toInt()
            val lastRow = ((y + viewHeight) / rowHeight).toInt().coerceAtMost(rows - 1)
            clipRect(left, top, width, height) {
                translate(left - x, top - y) {
                    drawImage(
                        grid.cells, dstOffset = IntOffset.Zero,
                        dstSize = IntSize(contentWidth.roundToInt(), contentHeight.roundToInt()),
                        filterQuality = FilterQuality.None,
                    )
                    for (h in grid.holes) {
                        if (h.row < firstRow || h.row > lastRow || h.to <= firstSlot || h.from > lastSlot) continue
                        drawRect(hatch, Offset(h.from * col, h.row * rowHeight), Size((h.to - h.from) * col, rowHeight))
                    }
                    if (!compact && col >= 8.dp.toPx()) {
                        for (s in firstSlot..lastSlot + 1) {
                            drawLine(gap, Offset(s * col, y), Offset(s * col, y + viewHeight), 1.dp.toPx())
                        }
                        if (!thin) for (r in firstRow..lastRow + 1) {
                            drawLine(gap, Offset(x, r * rowHeight), Offset(x + viewWidth, r * rowHeight), 1.dp.toPx())
                        }
                    }
                    // Transformer groups (TX1, TX2, TX3) while the rows are in plant order.
                    if (!compact) for (r in grid.breaks) {
                        drawLine(gap, Offset(x, r * rowHeight), Offset(x + viewWidth, r * rowHeight), 3.dp.toPx())
                    }
                }
            }

            // Hour labels and the source strip: fixed vertically, moving with the columns.
            clipRect(left, 0f, width, top) {
                translate(left - x, 0f) {
                    drawImage(
                        grid.strip, dstOffset = IntOffset(0, (top - pad - stripHeight).roundToInt()),
                        dstSize = IntSize(contentWidth.roundToInt(), stripHeight.roundToInt()),
                        filterQuality = FilterQuality.None,
                    )
                    if (!compact && times.isNotEmpty()) {
                        // The closest spacing (minutes) at which two labels do not touch; 5 minutes per column.
                        val room = times.first().third.size.width * 1.3f
                        val every = listOf(30, 60, 120, 180).firstOrNull { it / 5 * col >= room } ?: 360
                        for ((slot, minute, text) in times) {
                            if (minute % every != 0) continue
                            val w = text.size.width
                            val at = (slot * col - w / 2f).coerceIn(0f, (contentWidth - w).coerceAtLeast(0f))
                            drawText(text, topLeft = Offset(at, 0f))
                        }
                    }
                    mark.value?.let { (cell, text) ->
                        val centre = (cell.slot + 0.5f) * col
                        if (centre < x || centre > x + width - left) return@let // its column is panned away
                        // Kept whole inside what is visible, not only inside the day.
                        val w = text.size.width
                        val inset = 3.dp.toPx()
                        val last = min(contentWidth, x + width - left) - w - inset
                        val at = (centre - w / 2f).coerceIn(x + inset, max(x + inset, last))
                        pill(colors.inverseSurface, at - inset, 0f, w + 2 * inset, textHeight)
                        drawText(text, colors.inverseOnSurface, Offset(at, 0f))
                    }
                }
            }

            // May run a little past the grid, so that the box of a cell on its edge is whole. Everything else is clipped.
            mark.value?.let { (cell, _) ->
                val out = 4.dp.toPx()
                clipRect(left - out, top - out, width + out, height + out) {
                    translate(left - x, top - y) {
                        crosshair(cell, col, rowHeight, contentWidth, contentHeight, outline, hairline)
                    }
                }
            }

            if (grouped) {
                translate(0f, top) {
                    for (g in 0 until grid.starts.size - 1) {
                        val from = grid.starts[g] * rowHeight
                        val to = grid.starts[g + 1] * rowHeight
                        if (g % 2 == 1) drawRect(band, Offset(0f, from), Size(left - 4.dp.toPx(), to - from))
                        val text = groups.getValue(data.inverters[grid.order[grid.starts[g]]].id.substringBefore('-'))
                        drawText(text, topLeft = Offset(4.dp.toPx(), (from + to - text.size.height) / 2))
                    }
                }
            } else if (!compact && !thin) {
                clipRect(0f, top, left, height) {
                    translate(0f, top - y) {
                        labels(names, grid.order, grid.starts, rowHeight, left, band, firstRow..lastRow)
                        mark.value?.let { (cell, _) ->
                            val text = names[grid.order[cell.row]]
                            val at = cell.row * rowHeight + (rowHeight - text.size.height) / 2
                            pill(colors.inverseSurface, 1.dp.toPx(), at, left - 3.dp.toPx(), text.size.height.toFloat())
                            drawText(text, colors.inverseOnSurface, Offset(4.dp.toPx(), at))
                        }
                    }
                }
            }
        }
    }
}

private fun DrawScope.pill(color: Color, x: Float, y: Float, width: Float, height: Float) =
    drawRoundRect(color, Offset(x, y), Size(width, height), CornerRadius(4.dp.toPx()))

/** White on a dark hairline reads on the darkest purple and on the brightest yellow, in both themes. */
private fun DrawScope.crosshair(
    cell: Cell, col: Float, rowHeight: Float, width: Float, height: Float, outline: Stroke, hairline: Stroke,
) {
    // The box sits around the cell, not on it: a column can be only 3 dp wide.
    val out = 2.dp.toPx()
    val l = cell.slot * col - out
    val t = cell.row * rowHeight - out
    val r = l + col + 2 * out
    val b = t + rowHeight + 2 * out
    val x = (l + r) / 2
    val y = (t + b) / 2
    // Dark first, white on top; the guides stop at the box so that they do not cover the cell.
    for (pass in 0..1) {
        val ink = if (pass == 0) Color.Black.copy(alpha = 0.7f) else Color.White
        val w = (if (pass == 0) 3.dp else 1.dp).toPx()
        drawLine(ink, Offset(0f, y), Offset(l, y), w)
        drawLine(ink, Offset(r, y), Offset(width, y), w)
        drawLine(ink, Offset(x, 0f), Offset(x, t), w)
        drawLine(ink, Offset(x, b), Offset(x, height), w)
        drawRect(ink, Offset(l, t), Size(r - l, b - t), style = if (pass == 0) hairline else outline)
    }
}

private fun DrawScope.labels(
    names: List<TextLayoutResult>, order: List<Int>, starts: List<Int>,
    rowHeight: Float, width: Float, band: Color, visible: IntRange,
) {
    // Every other transformer on a tinted band.
    for (g in 1 until starts.size - 1 step 2) {
        drawRect(band, Offset(0f, starts[g] * rowHeight), Size(width - 4.dp.toPx(), (starts[g + 1] - starts[g]) * rowHeight))
    }
    for (row in visible) {
        val text = names[order[row]]
        drawText(text, topLeft = Offset(4.dp.toPx(), row * rowHeight + (rowHeight - text.size.height) / 2))
    }
}

// ---- legend ----

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HeatmapLegend(logger: Boolean, top: Double, modifier: Modifier = Modifier) {
    val dark = isSystemInDarkTheme()
    val hatch = rememberHatch(dark)
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val small = MaterialTheme.typography.labelSmall.copy(fontFeatureSettings = "tnum")
    val scale = remember { Brush.horizontalGradient(List(9) { Color(viridis(it / 8f)) }) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Column(Modifier.width(160.dp).semantics(mergeDescendants = true) { contentDescription = "Colour scale 0 to ${String.format(Locale.US, "%.2f", top)} kW per kWp, the highest of the day" }) {
                Canvas(Modifier.size(160.dp, 8.dp)) { drawRect(scale) }
                Row(Modifier.width(160.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    for (tick in listOf(0.0, top / 2, top)) Text(String.format(Locale.US, if (tick == 0.0) "0" else "%.2f", tick), style = small, color = muted)
                }
            }
            Text("kW/kWp", style = small, color = muted)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Canvas(Modifier.size(20.dp, 12.dp)) {
                    drawRect(noDataFill(dark))
                    drawRect(hatch)
                }
                Text("No data", Modifier.padding(start = 4.dp), style = small)
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("Source", style = small, color = muted)
            for ((name, color) in listOfNotNull("VCOM" to SourceBlue, ("Logger4000" to LoggerOrange).takeIf { logger }, "None" to NoDataGrey)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Canvas(Modifier.size(12.dp)) { drawRect(color) }
                    Text(name, Modifier.padding(start = 4.dp), style = small)
                }
            }
        }
    }
}
