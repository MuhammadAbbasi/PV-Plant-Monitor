package com.example.pvmonitor.logic

import com.example.pvmonitor.data.Alert
import com.example.pvmonitor.data.AlertCounts
import com.example.pvmonitor.data.AlertsResponse
import com.example.pvmonitor.data.Plant

private fun rank(severity: String) = when (severity) {
    "red" -> 0
    "yellow" -> 1
    else -> 2
}

/** What decides colour, order and counts: the class when the server gives one, its severity otherwise. */
val Alert.level: String get() = when (cls) { "now" -> "red"; "plan" -> "yellow"; "info" -> "grey"; else -> severity }

/** Nobody has dealt with it yet. */
val Alert.open: Boolean get() = handled == null

/** Alerts to read, one row per plant and kind however many inverters and times it covers. */
fun infoGroups(alerts: List<Alert>): List<List<Alert>> =
    alerts.groupBy { listOf(it.plant, it.origin, it.type) }.values.map { g -> g.sortedBy { it.tripTime.orEmpty() } }

/** Unique inside a deduplicated list, so it is also the row key. */
fun identity(a: Alert): List<String?> =
    if (a.id.isNotBlank()) listOf(a.plant, a.origin, a.id, a.tripTime)
    else listOf(a.plant, a.inverter, a.type, a.tripTime, a.message)

/** Each alert once: no repeats inside a list, and nothing in History that is still in Active. */
fun dedupeAlerts(response: AlertsResponse): AlertsResponse {
    val active = response.active.distinctBy(::identity)
    val open = active.mapTo(HashSet(), ::identity)
    return response.copy(active = active, history = response.history.distinctBy(::identity).filterNot { identity(it) in open })
}

/** Alerts that say the same thing about several inverters become one row; order of first appearance is kept. */
fun groupAlerts(alerts: List<Alert>): List<List<Alert>> =
    alerts.groupBy { listOf(it.plant, it.origin, it.type, it.severity, it.tripTime, it.recoveryTime, it.message, it.inverter == null) }
        .values.flatMap { same -> if (same.first().inverter != null) listOf(same) else same.map(::listOf) }

private val NUMBERED = Regex("""^(.*?)(\d+)$""")

/** "TX3-INV01 – TX3-INV12" for three or more consecutive numbers; other names are listed. */
fun inverterRanges(names: List<String>): String {
    val runs = mutableListOf<MutableList<String>>()
    var last: Pair<String, Int>? = null
    for (name in names.distinct().sorted()) {
        val key = NUMBERED.find(name)?.let { m -> m.groupValues[2].toIntOrNull()?.let { m.groupValues[1] to it } }
        val before = last
        if (key != null && before != null && key.first == before.first && key.second == before.second + 1) runs.last() += name
        else runs += mutableListOf(name)
        last = key
    }
    return runs.joinToString(", ") { if (it.size > 2) "${it.first()} – ${it.last()}" else it.joinToString(", ") }
}

/** Open alerts by severity; [counts] null: nobody knows. [partial]: some plant is unknown, so a 0 proves nothing. */
class OpenAlerts(val counts: AlertCounts?, val fromPlants: Boolean, val partial: Boolean)

/** From the alert list; while that is failing (or not there yet) from the counts that came with the plants. */
fun openAlerts(plants: List<Plant>, active: List<Alert>?, failing: Boolean): OpenAlerts {
    val known = plants.mapNotNull { it.alerts }
    val partial = known.size < plants.size
    if (known.isNotEmpty() && (failing || active == null)) {
        return OpenAlerts(AlertCounts(known.sumOf { it.red }, known.sumOf { it.yellow }, known.sumOf { it.grey }), true, partial)
    }
    val listed = active?.filter { it.open }?.groupingBy { rank(it.level) }?.eachCount()?.let {
        AlertCounts(it[0] ?: 0, it[1] ?: 0, it[2] ?: 0)
    }
    return OpenAlerts(listed, false, partial || failing)
}

/** Red, yellow, grey; newest tripTime first inside a severity, null last (same order as the server). */
fun sortAlerts(alerts: List<Alert>): List<Alert> =
    alerts.sortedWith(compareBy<Alert> { rank(it.level) }.thenByDescending { it.tripTime.orEmpty() })
