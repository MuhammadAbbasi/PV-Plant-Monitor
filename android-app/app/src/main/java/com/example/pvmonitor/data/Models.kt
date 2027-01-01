package com.example.pvmonitor.data

import com.example.pvmonitor.logic.trackerNumber
import com.example.pvmonitor.logic.trackerUnit
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull

// Mirrors the /api/mobile contract. null = the server has no value (never shown as 0).
// Fields without a default are the ones whose absence means the response is not ours.

@Serializable
data class PlantsResponse(
    val plants: List<Plant>,
    @SerialName("generated_at") val generatedAt: String? = null,
)

@Serializable
data class Plant(
    val id: String,
    val name: String = "",
    @SerialName("capacity_kwp") val capacityKwp: Double? = null,
    @SerialName("power_kw") val powerKw: Double? = null,
    @SerialName("energy_today_kwh") val energyTodayKwh: Double? = null,
    @SerialName("poa_wm2") val poaWm2: Double? = null,
    val pr: Double? = null,
    @SerialName("inverters_online") val invertersOnline: Int? = null,
    @SerialName("inverters_total") val invertersTotal: Int? = null,
    val alerts: AlertCounts? = null,
    @SerialName("data_time") val dataTime: String? = null,
    @SerialName("age_s") val ageS: Long? = null,
    val state: String = "nodata", // ok | stale | night | nodata
    val source: String = "none", // vcom | logger | none
    @SerialName("logger_since") val loggerSince: String? = null,
    @SerialName("sky_variable") val skyVariable: Boolean = false,
)

@Serializable
data class AlertCounts(
    val red: Int = 0,
    val yellow: Int = 0,
    val grey: Int = 0,
)

@Serializable
data class AlertsResponse(
    val active: List<Alert>,
    val history: List<Alert> = emptyList(),
    @SerialName("generated_at") val generatedAt: String? = null,
)

@Serializable
data class Alert(
    val id: String = "",
    val plant: String = "",
    val origin: String = "", // watchdog | plant2 | power_limit
    val inverter: String? = null,
    val type: String = "",
    val severity: String = "grey", // red | yellow | grey
    @SerialName("trip_time") val tripTime: String? = null,
    @SerialName("recovery_time") val recoveryTime: String? = null,
    val message: String = "",
    /** now (act at once) | plan (act in time) | info (read only); empty from a server that does not class alerts. */
    @SerialName("class") val cls: String = "",
    /** What someone already did with it, on any phone; null while it is open. */
    val handled: Handled? = null,
)

/** [action]: done | read | later, the last one until [until]. */
@Serializable
data class Handled(@SerialName("do") val action: String = "", val until: String? = null, val at: String? = null)

@Serializable
data class MarkResult(val marked: List<String> = emptyList())

/** Work someone planned, or an alert kept as something to do; shared by every phone. [start] and [end] are plant time. */
@Serializable
data class PlannedAction(
    val id: String = "",
    val title: String = "",
    val detail: String = "",
    val plant: String = "",
    val start: String? = null,
    val end: String? = null,
    /** The alert it was made from, as it read then. */
    val alert: PlannedAlert? = null,
    /** First and last tracker number the work is on; while it lasts they are not reported as stopped. */
    val trackers: List<Int>? = null,
    /** What is done: cleaning, thermography, ... */
    val kinds: List<String> = emptyList(),
    /** What it is on, as the person wrote it: inverters, strings, panels. */
    val on: Map<String, String> = emptyMap(),
    @SerialName("done_at") val doneAt: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    /** User name of who does it, and their name as people know it. */
    val assignee: String? = null,
    @SerialName("assignee_name") val assigneeName: String? = null,
    @SerialName("by_name") val byName: String? = null,
    @SerialName("done_by") val doneBy: String? = null,
    val comments: List<Comment> = emptyList(),
    /** Ids of the contract tasks this work covers. */
    val tasks: List<String> = emptyList(),
    /** The equipment taken along. */
    val tools: List<String> = emptyList(),
    /** The contract's class of a fault (critical, high, medium, low) and by when someone must be on site, plant time. */
    val priority: String? = null,
    @SerialName("site_by") val siteBy: String? = null,
    /** What was written when the work was closed. */
    val report: WorkReport? = null,
)

/** One entry of a task's thread; [photo] is the file name the server gave it. */
@Serializable
data class Comment(
    val id: String = "", val by: String = "", val name: String = "", val at: String? = null,
    val text: String = "", val photo: String? = null,
)

/** The signed-in person. The defaults are the shared login: an admin. */
@Serializable
data class Me(
    val username: String = "", val name: String = "", val role: String = "admin",
    val perms: List<String> = listOf("plan", "alerts", "read"),
) {
    val admin get() = role == "admin"

    /** plan: create, assign and delete work; alerts: mark alerts; read: ask the plant for a reading. */
    fun can(perm: String) = admin || perm in perms
}

@Serializable
data class Person(
    val username: String = "", val name: String = "", val role: String = "technician",
    val perms: List<String> = emptyList(), val disabled: Boolean = false,
)

@Serializable
data class People(val users: List<Person> = emptyList())

/** Safety rules and protective equipment for the kinds of work and plant parts in [applies]; for every work when that is empty. */
@Serializable
data class SafetyTopic(
    val key: String = "", val title: String = "", @SerialName("for") val applies: List<String> = emptyList(),
    val rules: List<String> = emptyList(), val dpi: List<String> = emptyList(),
)

/** What is known about one piece of equipment: its serial number and the day its calibration is valid until (ISO date). */
@Serializable
data class EquipmentInfo(val serial: String = "", @SerialName("cal_due") val calDue: String = "")

/** Planned work that holds a piece of equipment from [start] to [end], plant time. */
@Serializable
data class Booking(val id: String? = null, val title: String? = null, val start: String = "", val end: String = "", val who: String? = null)

/** What an admin sets up for planned work: who signs the documents, the equipment to choose from, the safety topics. */
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
@Serializable
data class WorkSetup(
    val author: String = "", val equipment: List<String> = emptyList(), val emergency: List<String> = emptyList(),
    val safety: List<SafetyTopic>,      // no default: it is always sent, also when empty
    /** By equipment name. Always sent: without it the server keeps what it had, as for an app from before serial numbers. */
    @kotlinx.serialization.EncodeDefault @SerialName("equipment_info") val equipmentInfo: Map<String, EquipmentInfo> = emptyMap(),
    /** By equipment name, the planned work that holds it, soonest first. From the server only. */
    val bookings: Map<String, List<Booking>> = emptyMap(),
)

@Serializable
data class PlannedAlert(val id: String = "", val inverter: String? = null, val type: String = "", val message: String = "")

@Serializable
data class TaskResult(val id: String = "", val status: String = "", val note: String = "")

@Serializable
data class WorkReport(
    val found: String = "", val cause: String = "", val type: String = "", val origin: String = "",
    @SerialName("down_from") val downFrom: String? = null, @SerialName("down_to") val downTo: String? = null,
    @SerialName("down_what") val downWhat: String = "", val cost: Double? = null,
    @SerialName("cost_extra") val costExtra: Boolean = false, val who: String = "", val tasks: List<TaskResult> = emptyList(),
)

/** One task of the maintenance contract. [state]: late, soon, ok, never (not done yet), daily (from remote), none (not scheduled). */
@Serializable
data class ContractTask(
    val id: String = "", val section: String = "", val text: String = "", val note: String = "", val kind: String = "",
    val tool: String = "", val freq: String = "", val days: Int? = null, val company: String = "",
    val last: String? = null, val due: String? = null, val left: Int? = null, val state: String = "none",
)

@Serializable
data class Contract(
    val plant: String = "", val tasks: List<ContractTask> = emptyList(),
    @SerialName("every_visit") val everyVisit: List<String> = emptyList(),
)

@Serializable
data class PlannedActions(val actions: List<PlannedAction> = emptyList())

@Serializable
data class ChartResponse(
    val plant: String = "",
    val date: String = "",
    @SerialName("capacity_kwp") val capacityKwp: Double? = null,
    val time: List<String> = emptyList(),
    @SerialName("power_kw") val powerKw: List<Double?> = emptyList(),
    @SerialName("poa_wm2") val poaWm2: List<Double?> = emptyList(),
    val source: String = "", // one char per slot: v, l, -
    @SerialName("energy_kwh") val energyKwh: Double? = null,
    val sunrise: String? = null,
    val sunset: String? = null,
    val state: String = "nodata",
    @SerialName("generated_at") val generatedAt: String? = null,
)

@Serializable
data class EnergyResponse(
    val plant: String = "",
    val days: List<EnergyDay> = emptyList(),
    @SerialName("generated_at") val generatedAt: String? = null,
)

@Serializable
data class EnergyDay(
    val date: String = "",
    @SerialName("energy_kwh") val energyKwh: Double? = null,
)

@Serializable
data class HeatmapResponse(
    val plant: String = "",
    val date: String = "",
    val time: List<String> = emptyList(),
    val inverters: List<HeatmapInverter> = emptyList(),
    val kw: Map<String, List<Double?>> = emptyMap(),
    val source: Map<String, String> = emptyMap(),
    val state: String = "nodata",
    @SerialName("generated_at") val generatedAt: String? = null,
)

@Serializable
data class HeatmapInverter(
    val id: String = "",
    val kwp: Double? = null,
)

@Serializable
data class InvertersResponse(
    val plant: String = "",
    val date: String = "",
    val time: List<String> = emptyList(),
    val inverters: List<HeatmapInverter> = emptyList(),
    val metrics: List<InverterMetric> = emptyList(),
    val status: Map<String, String> = emptyMap(),
    val state: String = "nodata",
)

/** One quantity for every inverter over the day. [worst]: which side of the others is the bad one (low, high, differs). */
@Serializable
data class InverterMetric(
    val key: String = "",
    val name: String = "",
    val unit: String = "",
    val worst: String = "low",
    val log: Boolean = false,
    val reference: Double? = null,
    val values: Map<String, List<Double?>> = emptyMap(),
)

/** The plant from above, in metres with y down: structures as rectangles, inverters and cabins as points. */
@Serializable
data class PlantMap(
    val plant: String = "",
    val w: Double = 1.0,
    val h: Double = 1.0,
    val rows: List<MapItem> = emptyList(),
    val inverters: List<MapItem> = emptyList(),
    val transformers: List<MapItem> = emptyList(),
    val updated: String? = null,
    /** The plant has trackers, so the map has a category for them. */
    val trackers: Boolean = false,
)

/** [s] is ok, warning, critical or none (no reading); [se] and [st] the same for production and for the tracker. [w] and [h] are 0 for a point. */
@Serializable
data class MapItem(
    val id: String = "",
    val t: String = "",
    val x: Double = 0.0,
    val y: Double = 0.0,
    val w: Double = 0.0,
    val h: Double = 0.0,
    val s: String = "none",
    val se: String = "none",
    val st: String = "none",
    val lines: List<MapLine> = emptyList(),
)

/** [c]: "e" for a production fact, "t" for a tracker one. */
@Serializable
data class MapLine(val t: String = "", val s: String = "none", val c: String = "")

@Serializable
data class SensorsResponse(
    val plant: String = "",
    val date: String = "",
    val time: List<String> = emptyList(),
    val series: List<SensorSeries> = emptyList(),
    @SerialName("generated_at") val generatedAt: String? = null,
)

@Serializable
data class SensorSeries(
    val name: String = "",
    val unit: String = "",
    val values: List<Double?> = emptyList(),
)

@Serializable
data class RefetchStart(
    val started: Boolean = false,
    val busy: Boolean = false,
    @SerialName("eta_s") val etaS: Int? = null,
    @SerialName("generated_at") val generatedAt: String? = null,
)

@Serializable
data class RefetchStatus(
    @SerialName("is_extracting") val isExtracting: Boolean = false,
    @SerialName("last_sync") val lastSync: String? = null,
    /** What the extraction is doing right now; null from an older server or when nothing runs. */
    val step: String? = null,
    @SerialName("generated_at") val generatedAt: String? = null,
)

/** The newest "read now" command of one source, as the plant PC last reported it. */
@Serializable
data class ReadState(
    val status: String? = null,
    val message: String? = null,
    val updated: String? = null,
)

@Serializable
data class PlantReads(
    @SerialName("agent_online") val agentOnline: Boolean = false,
    /** When the plant PC's command service last reported; null from an older server. */
    @SerialName("agent_seen") val agentSeen: String? = null,
    val tracker: ReadState? = null,
    val logger: ReadState? = null,
)

// ---- the web dashboard's own routes ----
// No fixed contract there, so every field is read as raw JSON: a missing or oddly typed one is null, not a failure.

internal val JsonElement?.text: String? get() = (this as? JsonPrimitive)?.takeUnless { it is JsonNull }?.content
internal val JsonElement?.number: Double? get() = (this as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() }
internal val JsonElement?.flag: Boolean? get() = (this as? JsonPrimitive)?.booleanOrNull
private val JsonElement?.fields: Map<String, JsonElement> get() = this as? JsonObject ?: emptyMap()
private val JsonElement?.items: List<JsonElement> get() = this as? JsonArray ?: emptyList()

/** One row of GET /api/trackers. [key] is the unit (NCU and TCU), [number] the plant-wide tracker number. */
data class Tracker(
    val key: String,
    val number: Int?,
    /** Under which the server files this unit's history. */
    val historyKey: String?,
    val name: String,
    /** "NCU 1 · TCU 74", empty when the server sent neither. */
    val unit: String,
    val actual: Double?,
    val target: Double?,
    val alarm: String?,
    val mode: String?,
    val lastUpdate: String?,
    /** The server's verdict: none | suspected | confirmed; empty from a server that does not judge. */
    val stop: String = "",
    /** Title of the planned work this tracker is under right now. */
    val planned: String? = null,
)

@Serializable
data class TrackerRows(val rows: List<JsonElement> = emptyList())

internal fun trackersOf(rows: List<JsonElement>): List<Tracker> = rows.mapIndexed { i, row ->
    val f = row.fields
    val ncu = f["ncu_id"].text
    val tcu = f["tcu_id"].text
    val no = f["tracker_no"].text
    val number = trackerNumber(no)
    val unit = listOfNotNull(ncu, tcu).joinToString(" ")
    Tracker(
        key = unit.ifEmpty { "#$i" }, number = number,
        historyKey = number?.toString(),
        name = number?.let { "Tracker $it" } ?: unit.ifEmpty { "Unnamed tracker" },
        unit = trackerUnit(ncu, tcu),
        actual = f["actual_angle"].number, target = f["target_angle"].number,
        alarm = f["alarm"].text, mode = f["mode"].text, lastUpdate = f["last_update"].text,
        stop = f["stop"].text.orEmpty(), planned = f["planned"].text,
    )
}.distinctBy { it.key } // the server's primary key; a repeat would crash the list

@Serializable
data class TrackerHistoryDto(
    val timestamps: List<JsonElement> = emptyList(),
    val trackers: Map<String, JsonElement> = emptyMap(),
)

class TrackerAngles(val actual: List<Double?>, val target: List<Double?>)

/** 36 hours of every tracker, by tracker number. */
class TrackerHistory(val times: List<String>, val byNumber: Map<String, TrackerAngles>)

internal fun historyOf(dto: TrackerHistoryDto) = TrackerHistory(
    dto.timestamps.map { it.text.orEmpty() },
    dto.trackers.mapValues { (_, t) ->
        val f = t.fields
        TrackerAngles(f["actual"].items.map { it.number }, f["target"].items.map { it.number })
    },
)

/** GET /api/plant/surveyed/inverter: only the per-string currents. Errors come as 200 {"error": ...}. */
@Serializable
data class InverterDetailDto(
    val error: JsonElement? = null,
    val production: JsonElement? = null,
    @SerialName("string_currents") val stringCurrents: List<JsonElement> = emptyList(),
)

data class StringInput(
    val mppt: Int?,
    val letter: String,
    val current: Double?,
    val status: String?,
    val reserve: Boolean,
    /** The server's comparison: current over the inverter's average. */
    val ratio: Double?,
    val inverterAverage: Double?,
)

class InverterStrings(val inputs: List<StringInput>, val commsLost: Boolean)

/** Inputs in MPPT order. */
internal fun stringsOf(dto: InverterDetailDto) =
    InverterStrings(inputsOf(dto.stringCurrents), dto.production.fields["comms_lost"].flag == true)

private fun inputsOf(rows: List<JsonElement>) = rows
    .map { it.fields }
    .filter { it.isNotEmpty() }
    .map {
        StringInput(
            it["mppt"].number?.toInt(), it["input_letter"].text.orEmpty(), it["current"].number,
            it["status"].text, it["is_reserve"].flag == true, it["ratio"].number, it["inverter_avg"].number,
        )
    }
    .sortedWith(compareBy({ it.mppt }, { it.letter }))

/** GET /api/mobile/strings/history: one inverter's strings through a day. [source]: vcom | logger | none. */
@Serializable
data class StringHistory(val source: String = "none", val time: List<String> = emptyList(), val rows: List<StringSeries> = emptyList())

/** [label] is the input, "3A"; [a] has one current per entry of the history's time. */
@Serializable
data class StringSeries(val label: String = "", val reserve: Boolean = false, val a: List<Double?> = emptyList())

/** GET /api/mobile/strings: every inverter's inputs at the newest reading. */
@Serializable
data class PlantStringsDto(
    val time: String? = null, val inverters: Map<String, List<JsonElement>> = emptyMap(),
    val source: String = "vcom", val per: String = "string",
)

/** [source]: vcom or logger. [per]: "string", or "mppt" where the plant only measures whole MPPTs. */
class PlantStrings(
    val time: String?, val byInverter: Map<String, List<StringInput>>, val source: String = "vcom", val per: String = "string",
)

internal fun plantStringsOf(dto: PlantStringsDto) = PlantStrings(dto.time, dto.inverters.mapValues { inputsOf(it.value) }, dto.source, dto.per)

/** GET /api/link_status */
@Serializable
data class LinkStatus(
    @SerialName("last_heartbeat") val lastHeartbeat: JsonElement? = null,
    val status: JsonElement? = null,
)

/** GET /api/vcom/status */
@Serializable
data class VcomStatus(
    val status: JsonElement? = null,
    @SerialName("last_checked") val lastChecked: JsonElement? = null,
    @SerialName("down_since") val downSince: JsonElement? = null,
)

/** GET /api/power_limit: only how fresh the Logger4000 feed is. */
@Serializable
data class LoggerFeed(
    @SerialName("age_s") val ageS: JsonElement? = null,
    val stale: JsonElement? = null,
)

/** The newest release on the server; all null when there is none. */
@Serializable
data class AppInfo(
    @SerialName("version_code") val versionCode: Long? = null,
    @SerialName("version_name") val versionName: String? = null,
    val size: Long? = null,
)
