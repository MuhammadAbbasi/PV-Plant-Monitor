package com.example.pvmonitor.logic

import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.math.abs

/** Now as the server writes it: naive Europe/Rome. */
fun plantNow(): LocalDateTime = LocalDateTime.now(ZoneId.of("Europe/Rome"))

/** Whole seconds since a server timestamp, never negative; null when there is none. */
fun secondsAgo(iso: String?, now: LocalDateTime = plantNow()): Long? =
    serverTime(iso)?.let { Duration.between(it, now).seconds.coerceAtLeast(0) }

// ---- trackers ----

const val TRACKER_TOTAL = 370
const val TRACKER_OFFLINE_S = 60 * 60L // the site sends about every 30 min

// ponytail: the server's tracker_deviation setting is not sent to the phone; 6° is its map's default.
const val TRACKER_OFF_TARGET_DEG = 6.0

/** Declared worst first: the order of the problem list. */
enum class TrackerState(val label: String) {
    STOPPED("Stopped"), ALARM("Alarm"), SUSPECTED("Checking"), MODE("Other mode"), PLANNED("Planned work"),
    OFFLINE("Offline"), TRACKING("Tracking")
}

/** As the server's get_stopped_trackers: white is an empty alarm cell. Grey is the web dashboard's own addition. */
private val HEALTHY_ALARMS = setOf("", "none", "normal", "ok", "green", "white", "blue_ok", "grey")

private fun modeOf(mode: String?) = mode?.trim()?.uppercase().orEmpty()

/**
 * Offline: nothing for over an hour. Alarm: any indicator not in [HEALTHY_ALARMS]. Stopped: off its target on two
 * readings without turning ([stop] "confirmed"). Checking: off its target, to be confirmed by the next reading.
 * Mode: where it should be, but in a mode someone or the system set. The angle is judged in every mode: a
 * tracker that does not reach its wind stow matters more than one that is late following the sun.
 * Planned work: someone put it where it is ([planned]), so neither its angle nor its mode is a finding.
 */
fun trackerState(
    alarm: String?, mode: String?, actual: Double?, target: Double?, lastUpdate: String?,
    now: LocalDateTime = plantNow(), stop: String = "", planned: Boolean = false,
): TrackerState {
    val age = secondsAgo(lastUpdate, now)
    return when {
        age == null || age > TRACKER_OFFLINE_S -> TrackerState.OFFLINE
        alarm?.trim()?.lowercase().orEmpty() !in HEALTHY_ALARMS -> TrackerState.ALARM
        planned -> TrackerState.PLANNED
        stop == "confirmed" -> TrackerState.STOPPED
        stop == "suspected" -> TrackerState.SUSPECTED
        // a server that does not judge: off target is a suspicion, never a stop
        stop.isEmpty() && actual != null && target != null && abs(actual - target) > TRACKER_OFF_TARGET_DEG -> TrackerState.SUSPECTED
        modeOf(mode) != "AM" -> TrackerState.MODE
        else -> TrackerState.TRACKING
    }
}

/** How far from its target, in whole degrees; null without both angles. */
fun offTarget(actual: Double?, target: Double?): Int? =
    if (actual == null || target == null) null else Math.round(abs(actual - target)).toInt()

/** What a row says: why it is not simply tracking. */
fun trackerText(state: TrackerState, mode: String?, off: Int? = null): String {
    val by = off?.let { " by $it°" }.orEmpty()
    return when (state) {
        TrackerState.STOPPED -> "Stopped · off target$by"
        TrackerState.SUSPECTED -> "Off target$by · checking the next reading"
        TrackerState.MODE -> when (modeOf(mode)) {
            "WM" -> "Wind stow"
            "" -> "No mode"
            else -> "${mode!!.trim()} mode"
        }
        else -> "${state.label} · ${mode?.trim().orEmpty().ifEmpty { "—" }}"
    }
}

private fun firstNumber(s: String?) = s?.let { Regex("\\d+").find(it)?.value?.toIntOrNull() }?.takeIf { it > 0 }

/** The plant-wide number. Only the server knows it: NCU 1 TCU 74 is tracker 29, no sum gives it. */
fun trackerNumber(trackerNo: String?): Int? = firstNumber(trackerNo)

/** "NCU 1 · TCU 74": the other way SCADA names a tracker. */
fun trackerUnit(ncu: String?, tcu: String?): String =
    listOfNotNull(firstNumber(ncu)?.let { "NCU $it" }, firstNumber(tcu)?.let { "TCU $it" }).joinToString(" · ")

// ---- strings ----

/** Declared so that NORMAL, RESERVE and NODATA are not warnings. */
enum class StringClass { NORMAL, LOW, ZERO, NODATA, RESERVE }

fun median(values: List<Double>): Double? {
    if (values.isEmpty()) return null
    val s = values.sorted()
    return (s[(s.size - 1) / 2] + s[s.size / 2]) / 2
}

/**
 * The server's own verdict, so phone and web map agree. Only when it sends none: zero or absent, or lower than
 * the median by over 10 %.
 */
fun stringClass(status: String?, current: Double?, median: Double?, reserve: Boolean = false, commsLost: Boolean = false): StringClass = when {
    reserve || status == "reserve" -> StringClass.RESERVE
    commsLost || status == "offline" -> StringClass.NODATA
    status == "disconnected" -> StringClass.ZERO
    status == "under_observation" -> StringClass.LOW
    status == "normal" -> StringClass.NORMAL
    status != null -> StringClass.NODATA // a verdict this app does not know: no guess of our own
    current == null || current < 0.2 -> StringClass.ZERO
    median != null && current < median * 0.9 -> StringClass.LOW
    else -> StringClass.NORMAL
}

// ---- sensors ----

/** Slot and value of the newest measurement; null when the series has none. */
fun latestValue(values: List<Double?>): Pair<Int, Double>? {
    val i = values.indexOfLast { it != null }
    return if (i < 0) null else i to values[i]!!
}

// ---- re-fetch ----

/**
 * Done = nothing running and data newer than the request; [since] and [lastSync] are both server time. A null [since]
 * is somebody else's extraction, whose start is not known: done as soon as it stops running.
 */
val READ_PENDING = setOf("sent", "accepted", "running")

/**
 * A few words for a "read now" command: when and how it ended. The plant PC's own report of a finished read is a
 * paragraph (file names, counts) and is left out; only what it is doing right now, or why it failed, is passed on.
 */
fun readStatusText(status: String?, message: String?, updated: String?, today: LocalDate = plantToday()): String? {
    val detail = message?.takeIf { it.isNotBlank() }
    val text = when (status) {
        // no dots here: the screen adds moving ones while a read is under way
        "sent" -> "Connecting with SCADA PC"
        "accepted" -> "SCADA PC received the request"
        "running" -> detail?.trimEnd('.', '…', ' ') ?: "Working"
        "done" -> "Done"
        "failed", "rejected" -> "Failed" + (detail?.let { " · $it" } ?: "")
        "expired" -> "No answer from the SCADA PC"
        else -> return null
    }
    val at = clock(updated, today)?.takeIf { status !in READ_PENDING }
    return (at?.let { "$it · " } ?: "") + text
}

fun refetchFinished(isExtracting: Boolean, lastSync: String?, since: LocalDateTime?): Boolean =
    !isExtracting && (since == null || serverTime(lastSync)?.isAfter(since) == true)
