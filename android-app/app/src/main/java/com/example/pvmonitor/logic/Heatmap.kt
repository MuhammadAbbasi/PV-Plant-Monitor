package com.example.pvmonitor.logic

import com.example.pvmonitor.data.HeatmapResponse

/** Unclamped kW per kWp; null when there is no value or no usable capacity. */
fun cellPower(data: HeatmapResponse, inverter: Int, slot: Int): Double? {
    val inv = data.inverters.getOrNull(inverter) ?: return null
    val kwp = inv.kwp?.takeIf { it > 0 } ?: return null
    return data.kw[inv.id]?.getOrNull(slot)?.let { it / kwp }
}

/** Top of the colour scale: the day's highest specific power, so a dull winter day still uses every colour. */
fun heatTop(data: HeatmapResponse): Double =
    data.inverters.indices.maxOfOrNull { i -> data.time.indices.maxOfOrNull { cellPower(data, i, it) ?: 0.0 } ?: 0.0 }
        ?.takeIf { it > 0 } ?: 1.0

fun sourceChar(data: HeatmapResponse, inverter: Int, slot: Int): Char =
    data.inverters.getOrNull(inverter)?.let { data.source[it.id]?.getOrNull(slot) } ?: '-'

/** Mean specific power over the slots that have a value; null when none has. */
fun meanPower(data: HeatmapResponse, inverter: Int): Double? {
    var sum = 0.0
    var n = 0
    for (slot in data.time.indices) {
        sum += cellPower(data, inverter, slot) ?: continue
        n++
    }
    return if (n == 0) null else sum / n
}

/**
 * Inverter indices in row order. Worst first: an inverter with no value all day leads, then ascending mean, where a
 * slot it misses while at least half of the others report counts as 0 (a lost inverter must rise). Ranking only.
 */
fun rowOrder(data: HeatmapResponse, worstFirst: Boolean): List<Int> {
    val all = data.inverters.indices.toList()
    if (!worstFirst) return all
    val power = all.map { i -> data.time.indices.map { cellPower(data, i, it) } }
    val reporting = data.time.indices.map { slot -> power.count { it[slot] != null } }
    // Without a usable capacity an inverter can never report, so it is not one of the others.
    val others = data.inverters.count { (it.kwp ?: 0.0) > 0 } - 1
    val mean = power.map { own ->
        if (own.all { it == null }) return@map -Double.MAX_VALUE
        val counted = own.indices.mapNotNull { own[it] ?: 0.0.takeIf { _ -> others > 0 && reporting[it] * 2 >= others } }
        counted.average()
    }
    return all.sortedBy { mean[it] }
}

/** Percent above (+) or below (−) the plant median specific power of that slot; null if it cannot be said. */
fun medianDeviation(data: HeatmapResponse, inverter: Int, slot: Int): Double? {
    val own = cellPower(data, inverter, slot) ?: return null
    val all = data.inverters.indices.mapNotNull { cellPower(data, it, slot) }.sorted()
    val median = (all[(all.size - 1) / 2] + all[all.size / 2]) / 2
    return if (median <= 0) null else (own - median) / median * 100
}

/** No value to paint: hatched. In the source view that is what the source char says. */
fun isHole(data: HeatmapResponse, inverter: Int, slot: Int, showSource: Boolean): Boolean =
    if (showSource) sourceChar(data, inverter, slot).let { it != 'v' && it != 'l' }
    else cellPower(data, inverter, slot) == null

class Palette(val vcom: Int, val logger: Int, val none: Int, val hole: Int)

/** One ARGB pixel per cell, row by row in [order]; columns are slots. */
fun heatmapPixels(data: HeatmapResponse, order: List<Int>, showSource: Boolean, palette: Palette): IntArray {
    val cols = data.time.size
    val top = heatTop(data)
    return IntArray(order.size * cols) {
        val inverter = order[it / cols]
        val slot = it % cols
        if (showSource) {
            when (sourceChar(data, inverter, slot)) {
                'v' -> palette.vcom
                'l' -> palette.logger
                else -> palette.none
            }
        } else {
            cellPower(data, inverter, slot)?.let { v -> viridis((v / top).toFloat()) } ?: palette.hole
        }
    }
}

data class Cell(val row: Int, val slot: Int)

/** Where a stored selection (plant, date, inverter id, time) sits in this payload; null once it is not in it. */
fun findCell(data: HeatmapResponse, order: List<Int>, picked: List<String>?): Cell? {
    val (plant, date, id, time) = picked ?: return null
    if (plant != data.plant || date != data.date) return null
    val row = order.indexOfFirst { data.inverters[it].id == id }
    val slot = data.time.indexOf(time)
    return if (row < 0 || slot < 0) null else Cell(row, slot)
}

/** Auto-scroll while scrubbing: -1..1, growing over the last [zone] px before [start] or [end], full beyond them. */
fun edgeSpeed(pos: Float, start: Float, end: Float, zone: Float): Float = when {
    pos < start + zone -> -((start + zone - pos) / zone).coerceAtMost(1f)
    pos > end - zone -> ((pos - (end - zone)) / zone).coerceAtMost(1f)
    else -> 0f
}

/** Touch position -> cell; null on the labels or outside the grid. All lengths in px. */
fun cellAt(
    x: Float, y: Float, left: Float, top: Float, scrollX: Float, scrollY: Float,
    colWidth: Float, rowHeight: Float, cols: Int, rows: Int,
): Cell? {
    if (x < left || y < top || colWidth <= 0 || rowHeight <= 0) return null
    val slot = ((x - left + scrollX) / colWidth).toInt()
    val row = ((y - top + scrollY) / rowHeight).toInt()
    return if (slot < cols && row < rows) Cell(row, slot) else null
}
