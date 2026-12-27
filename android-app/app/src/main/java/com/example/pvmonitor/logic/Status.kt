package com.example.pvmonitor.logic

import com.example.pvmonitor.data.Plant

enum class Status(val label: String) {
    CRITICAL("Critical"), WARNING("Warning"), STALE("Old data"), NIGHT("Night"), NO_DATA("No data"), UNKNOWN("Unknown"), OFFLINE("Not updating"), OK("OK")
}

/** Card dot: critical beats everything; then warning/stale; then no data / night. [offline]: the server is unreachable. */
fun plantStatus(p: Plant, offline: Boolean = false): Status = when {
    (p.alerts?.red ?: 0) > 0 -> Status.CRITICAL
    p.state == "stale" -> Status.STALE
    p.alerts == null -> Status.UNKNOWN // never "OK" without knowing
    p.alerts.yellow > 0 -> Status.WARNING
    offline && (p.state == "night" || p.state == "ok") -> Status.OFFLINE // "OK" was true at the last contact only
    p.state == "night" -> Status.NIGHT
    p.state == "ok" -> Status.OK
    else -> Status.NO_DATA
}

/** Plants with critical alerts, then stale or without data, then the rest. */
fun sortPlants(plants: List<Plant>): List<Plant> = plants.sortedBy {
    when {
        (it.alerts?.red ?: 0) > 0 -> 0
        it.state == "stale" || it.state == "nodata" || it.alerts == null -> 1
        else -> 2
    }
}

/** While data is old or missing, a 0 is not a measurement. */
fun Plant.measured(v: Double?): Double? = v.takeUnless { (state == "stale" || state == "nodata") && it == 0.0 }

/** A portfolio sum that says who is not in it. value == null: nobody is. */
class Total(val value: Double?, val included: List<Plant>, val missing: List<String>)

fun total(plants: List<Plant>, value: (Plant) -> Double?): Total {
    // "nodata" may carry an older day's figures, which do not belong in today's total.
    val read = plants.map { it to if (it.state == "nodata") null else it.measured(value(it)) }
    val included = read.filter { it.second != null }
    return Total(
        if (included.isEmpty()) null else included.sumOf { it.second!! },
        included.map { it.first },
        read.filter { it.second == null }.map { it.first.name.ifBlank { it.first.id } },
    )
}
