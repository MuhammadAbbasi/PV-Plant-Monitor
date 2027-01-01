package com.example.pvmonitor.logic

import com.example.pvmonitor.data.Alert
import com.example.pvmonitor.data.AlertCounts
import com.example.pvmonitor.data.AlertsResponse
import com.example.pvmonitor.data.Plant
import com.example.pvmonitor.data.PlannedAction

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

/**
 * Alerts that say the same thing about several inverters become one row, also when they began at different times
 * (a cabin's inverters are noticed one after the other); order of first appearance is kept, oldest first inside a row.
 */
fun groupAlerts(alerts: List<Alert>): List<List<Alert>> =
    alerts.groupBy { listOf(it.plant, it.origin, it.type, it.severity, it.recoveryTime == null, it.message, it.inverter == null) }
        .values.flatMap { same -> if (same.first().inverter != null) listOf(same.sortedBy { it.tripTime.orEmpty() }) else same.map(::listOf) }

/** One line per alert of a merged card, oldest first: "TX1-INV04 · 08:12 · what it says". */
fun alertLines(alerts: List<Alert>): List<String> = alerts.sortedBy { it.tripTime.orEmpty() }.map { a ->
    listOfNotNull(a.inverter, clock(a.tripTime), plain(a.message).takeIf { it.isNotBlank() }).joinToString(" · ")
}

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

/** "5:30", "0530", "17" or "17.45" as a time of day; null when it is none. */
fun parseTime(text: String): java.time.LocalTime? {
    val parts = text.trim().split(':', '.', ' ').filter { it.isNotEmpty() }
    val (h, m) = when {
        parts.size == 2 -> parts[0].toIntOrNull() to parts[1].toIntOrNull()
        parts.size == 1 && parts[0].length > 2 -> parts[0].dropLast(2).toIntOrNull() to parts[0].takeLast(2).toIntOrNull()
        parts.size == 1 -> parts[0].toIntOrNull() to 0
        else -> return null
    }
    return if (h != null && m != null && h in 0..23 && m in 0..59) java.time.LocalTime.of(h, m) else null
}

/** "Tomorrow 05:30 – 12:00"; the day alone for work set at midnight with no end; "" when no time was set. */
fun plannedWhen(start: String?, end: String?, today: java.time.LocalDate = plantToday()): String {
    val s = serverTime(start) ?: return ""
    val e = serverTime(end)
    fun fmt(t: java.time.LocalDateTime, pattern: String) = t.format(java.time.format.DateTimeFormatter.ofPattern(pattern, java.util.Locale.US))
    val day = when (s.toLocalDate()) {
        today -> "Today"
        today.plusDays(1) -> "Tomorrow"
        else -> fmt(s, "d MMM")
    }
    return when {
        e == null && s.toLocalTime() == java.time.LocalTime.MIDNIGHT -> day
        e == null -> "$day ${fmt(s, "HH:mm")}"
        e.toLocalDate() == s.toLocalDate() -> "$day ${fmt(s, "HH:mm")} – ${fmt(e, "HH:mm")}"
        else -> "$day ${fmt(s, "HH:mm")} – ${fmt(e, "d MMM HH:mm")}"
    }
}

/** "now" while the work is on (to the end of its day when it has no end), "late" after, "" before or without a time. */
fun plannedState(start: String?, end: String?, now: java.time.LocalDateTime = plantNow()): String {
    val s = serverTime(start) ?: return ""
    val e = serverTime(end) ?: s.toLocalDate().plusDays(1).atStartOfDay()
    return when {
        now < s -> ""
        now <= e -> "now"
        else -> "late"
    }
}

/** When a contract task is due, in words: "85 days late", "due today", "due in 5 days", "never done"; "" when it has no due date. */
fun dueWords(state: String, left: Int?): String = when {
    state == "never" -> "never done"
    left == null -> ""
    left < 0 -> "${-left} days late"
    left == 0 -> "due today"
    else -> "due in $left days"
}

/** Soonest first; work without a time after the rest, oldest first. */
fun sortPlanned(actions: List<PlannedAction>): List<PlannedAction> =
    actions.sortedWith(compareBy<PlannedAction> { it.start == null }.thenBy { it.start }.thenBy { it.createdAt })

/** The plant part a section of the contract is about ("3. Inverter" is inverters); none for reporting. */
fun partOfSection(section: String): String? = when (section.trim().takeWhile { it.isDigit() }.toIntOrNull()) {
    1 -> "panels"; 2 -> "string_boxes"; 3 -> "inverters"; 4 -> "lv_panels"; 5 -> "transformers"; 6 -> "mv_panels"; 7 -> "cabins"
    8 -> "cables"; 9 -> "grounds"; 10 -> "cctv"; 11 -> "meteo"; 12 -> "aux"; 13 -> "monitoring"; else -> null
}

/** The contract's kind of a task in the words of the plan form. */
fun kindOfTask(kind: String): String? = when (kind.trim().lowercase()) {
    "ispezione/controllo" -> "Inspection"; "verifica efficienza" -> "Efficiency check"; "monitoraggio" -> "Monitoring"
    "pulizia" -> "Cleaning"; "termografia" -> "Thermography"; "report" -> "Report"; else -> null
}
