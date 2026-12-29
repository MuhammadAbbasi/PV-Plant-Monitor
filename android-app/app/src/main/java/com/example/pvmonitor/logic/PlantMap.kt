package com.example.pvmonitor.logic

import com.example.pvmonitor.data.MapItem
import com.example.pvmonitor.data.PlantMap
import kotlin.math.hypot

/** What is shown of the map: the world point at the centre of the view and how many pixels a metre takes. */
data class MapView(val cx: Double, val cy: Double, val scale: Double) {
    fun x(world: Double, width: Float) = ((world - cx) * scale + width / 2).toFloat()
    fun y(world: Double, height: Float) = ((world - cy) * scale + height / 2).toFloat()
}

/** The scale at which the whole plant fits the view. */
fun fitScale(map: PlantMap, width: Float, height: Float): Double = minOf(width / map.w, height / map.h)

fun fit(map: PlantMap, width: Float, height: Float) = MapView(map.w / 2, map.h / 2, fitScale(map, width, height))

/** Pan by [dx], [dy] pixels and zoom by [zoom] about the pixel ([px], [py]); between the whole plant and 60 times closer. */
fun MapView.moved(map: PlantMap, width: Float, height: Float, px: Float, py: Float, dx: Float, dy: Float, zoom: Float): MapView {
    val base = fitScale(map, width, height)
    val next = (scale * zoom).coerceIn(base, base * 60)
    // The world point under the fingers stays under them.
    val wx = cx + (px - width / 2) / scale
    val wy = cy + (py - height / 2) / scale
    return MapView(
        (wx - (px - width / 2 + dx) / next).coerceIn(0.0, map.w), (wy - (py - height / 2 + dy) / next).coerceIn(0.0, map.h), next,
    )
}

fun MapItem.centreX() = x + w / 2
fun MapItem.centreY() = y + h / 2

/** A view centred on [item], close enough to tell it from its neighbours; never further out than it already is. */
fun MapView.on(item: MapItem, map: PlantMap, width: Float, height: Float): MapView =
    MapView(item.centreX(), item.centreY(), maxOf(scale, fitScale(map, width, height) * 5))

/**
 * What a tap at pixel ([px], [py]) means: an inverter within [reach] pixels wins (it is the small target),
 * then the structure under or nearest to the finger within [reach]. Null on empty ground.
 */
fun hit(map: PlantMap, view: MapView, width: Float, height: Float, px: Float, py: Float, reach: Float): MapItem? {
    val wx = view.cx + (px - width / 2) / view.scale
    val wy = view.cy + (py - height / 2) / view.scale
    val r = reach / view.scale
    map.inverters.minByOrNull { hypot(it.x - wx, it.y - wy) }?.takeIf { hypot(it.x - wx, it.y - wy) <= r }?.let { return it }
    fun gap(i: MapItem) = hypot(maxOf(i.x - wx, 0.0, wx - i.x - i.w), maxOf(i.y - wy, 0.0, wy - i.y - i.h))
    return map.rows.minByOrNull(::gap)?.takeIf { gap(it) <= r / 2 }
}

/** An item's severity in a category of the map: "e" production, "t" trackers, anything else both. */
fun MapItem.severity(category: String) = when (category) { "e" -> se; "t" -> st; else -> s }

/** Everything with a warning or worse in [category], the critical ones first, inverters before structures. */
fun faults(map: PlantMap, category: String = ""): List<MapItem> =
    (map.inverters + map.rows).filter { it.severity(category).let { s -> s == "critical" || s == "warning" } }
        .sortedBy { if (it.severity(category) == "critical") 0 else 1 }
