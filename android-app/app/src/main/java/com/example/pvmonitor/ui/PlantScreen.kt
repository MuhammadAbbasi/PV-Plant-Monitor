package com.example.pvmonitor.ui

import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.node.Ref
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.example.pvmonitor.data.PlantsResponse
import com.example.pvmonitor.logic.groupAlerts
import com.example.pvmonitor.logic.identity
import kotlinx.coroutines.delay
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.example.pvmonitor.data.Api
import com.example.pvmonitor.data.ChartResponse
import com.example.pvmonitor.data.EnergyDay
import com.example.pvmonitor.data.HeatmapResponse
import com.example.pvmonitor.data.Plant
import com.example.pvmonitor.logic.clock
import com.example.pvmonitor.logic.energy
import com.example.pvmonitor.logic.kw
import com.example.pvmonitor.logic.plantToday
import com.example.pvmonitor.logic.sortAlerts
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt
import androidx.compose.runtime.remember

/** True while the landscape graph owns the screen: the activity hides its top and bottom bars. */
var chartFullScreen by mutableStateOf(false)
    private set

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlantScreen(plantId: String, nav: NavController, api: Api, plants: Loaded<PlantsResponse>, refreshPlants: () -> Unit) {
    val tabs = listOfNotNull(
        "Overview", "Map", "Inverters", "Heatmap",
        "Trackers".takeIf { plantId == "plant1" }, "Strings",
        "Sensors",
    )
    var tab by rememberSaveable { mutableStateOf("Overview") }
    var range by rememberSaveable { mutableStateOf("Day") }
    var daysBack by rememberSaveable { mutableIntStateOf(0) } // 0 = today, so it follows midnight

    val saved = rememberSaveableStateHolder() // keeps the heatmap zoom, scroll and toggles across tab switches
    val today = plantToday()
    val date = today.minusDays(daysBack.toLong())
    val span = if (range == "Month") 30L else 7L
    val start = today.minusDays(span - 1)
    val overview = tab == "Overview"

    val (alerts, refreshAlerts) = rememberPolled("alerts:$plantId".takeIf { overview }) { api.alerts(plantId) }
    val (chart, refreshChart) = rememberPolled("chart:$plantId:$date".takeIf { overview && range == "Day" }) {
        api.chart(plantId, date.toString())
    }
    val (energyData, refreshEnergy) = rememberPolled("energy:$plantId:$start:$today".takeIf { overview && range != "Day" }) {
        api.energy(plantId, start.toString(), today.toString())
    }
    // The preview is always today; the tab follows the date arrows. For today they share one cached answer.
    val heatDate = if (overview) today else date
    val heatKey = "heatmap:$plantId:$heatDate"
    val (heatmap, refreshHeatmap) = rememberPolled(heatKey.takeIf { overview || tab == "Heatmap" }) {
        api.heatmap(plantId, heatDate.toString())
    }
    // The inverter graph is always today's: when the day graph shows another day or a range, today's irradiance is fetched too.
    val sameDay = range == "Day" && daysBack == 0
    val (extra, refreshExtra) = rememberPolled("chart:$plantId:$today".takeIf { overview && !sameDay }) {
        api.chart(plantId, today.toString())
    }
    val todayChart = if (sameDay) chart.value else extra.value
    val shownChart = held(chart)
    val dimChart = chart.value == null || chart.error != null || chart.value.state == "stale"
    val bars = Loaded(energyData.value?.let { everyDay(it.days, start, span) }, energyData.error, energyData.loading)
    val shownBars = held(bars)
    val dimBars = bars.value == null || bars.error != null
    val refresh = { refreshPlants(); refreshAlerts(); refreshChart(); refreshEnergy(); refreshHeatmap(); refreshExtra() }

    val fetch = viewModel<Refetch>(key = "refetch:$plantId")
    val env = LocalPollEnv.current
    val refreshNow by rememberUpdatedState(refresh)
    LaunchedEffect(fetch.finished) {
        if (fetch.finished == 0) return@LaunchedEffect
        // Now, and once more when the server's own read cache (up to about 60 s) has surely expired.
        for (wait in longArrayOf(0, 45_000)) {
            delay(wait)
            // Plant 1's string currents come from the same extraction; their keys name the inverter, not the plant.
            env.cache.values.keys.removeAll {
                val key = it.toString()
                plantId in key || (plantId == "plant1" && key.startsWith("strings:"))
            }
            refreshNow()
            fetch.reloads++
        }
        fetch.finished = 0
    }

    // The wait for an extraction: here, not in the lazy list, and only while this screen is visible.
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(Unit) { fetch.check(api, plantId) }
    LaunchedEffect(fetch.following, owner) {
        if (!fetch.following) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { fetch.follow(api, plantId, env.onUnauthorized) }
    }

    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    // Phones only: a tablet or a split screen keeps its tabs and bars. The close button leaves until the next rotation.
    var exited by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(landscape) { if (!landscape) exited = false }
    val full = landscape && overview && range == "Day" && !exited &&
        LocalConfiguration.current.smallestScreenWidthDp < 600
    DisposableEffect(full) {
        chartFullScreen = full
        onDispose { chartFullScreen = false }
    }

    BackHandler(full) { exited = true }

    if (full) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.displayCutout).padding(horizontal = 16.dp)) {
            chart.error?.let { ErrorBanner(it, refreshChart) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { exited = true }) { Icon(Icons.Filled.Close, "Exit full screen") }
                Box(Modifier.weight(1f)) { DateArrows(date, today, onPrevious = { daysBack++ }, onNext = { daysBack-- }) }
            }
            DayChart(shownChart, dimChart, chart.error, Modifier.fillMaxWidth().weight(1f))
        }
        return
    }

    Column(Modifier.fillMaxSize()) {
        PrimaryScrollableTabRow(selectedTabIndex = tabs.indexOf(tab).coerceAtLeast(0), edgePadding = 0.dp, containerColor = Color.Transparent) {
            for (name in tabs) Tab(
                selected = tab == name, onClick = { tab = name }, text = { Text(name) },
                selectedContentColor = MaterialTheme.colorScheme.primary,
                unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (tab == "Heatmap") {
            saved.SaveableStateProvider("heatmap") {
                HeatmapTab(heatmap, date, today, onPrevious = { daysBack++ }, onNext = { daysBack-- }, onRetry = refreshHeatmap)
            }
        }
        val plant = plants.value?.plants?.firstOrNull { it.id == plantId }
        when (tab) {
            "Inverters" -> InvertersTab(api, plantId, date, today, onPrevious = { daysBack++ }, onNext = { daysBack-- })
            "Map" -> MapTab(api, plantId)
            "Trackers" -> TrackersTab(api)
            "Strings" -> {
                // Only for its inverter list, which hardly ever changes: the cached heatmap will do.
                val (list, refreshList) = rememberPolled(heatKey, intervalMs = 30 * 60_000L) {
                    api.heatmap(plantId, heatDate.toString())
                }
                StringsTab(api, today, list, refreshList, plant, plants.error != null, fetch.reloads)
            }
            "Sensors" -> SensorsTab(
                api, plantId, date, today, plant, plants.error != null,
                onPrevious = { daysBack++ }, onNext = { daysBack-- },
            )
        }
        if (!overview) return@Column

        val error = plants.error ?: (chart.error ?: energyData.error)?.let { "Graph not updating. $it" }
            ?: pollError(null, alerts.error) ?: heatmap.error?.let { "Heatmap not updating. $it" }
        ScreenList(plants.loading || chart.loading || energyData.loading || alerts.loading || heatmap.loading, refresh) {
            error?.let { item { ErrorBanner(it, refresh) } }
            item {
                when {
                    plants.value != null -> Kpis(plant, plants.error != null)
                    plants.error != null -> NoValueYet(plants.error)
                    else -> Skeleton(Modifier.fillMaxWidth().height(160.dp))
                }
            }
            item { FetchNewData(fetch, api, plantId) }
            item { Text("Active alerts", style = MaterialTheme.typography.titleMedium) }
            val active = alerts.value?.active
            // The server can fail to evaluate a plant's alerts: that is "unknown", never "none".
            val unknown = plants.value?.plants?.any { it.id == plantId && it.alerts == null } == true
            if (unknown && !(active == null && alerts.error != null)) item { Notice("Alerts unavailable for this plant") }
            val groups = active?.let { groupAlerts(sortAlerts(it)) }
            when {
                groups == null -> item {
                    if (alerts.error != null) Notice("Alerts unavailable for this plant") // the banner says why
                    else Skeleton(Modifier.fillMaxWidth().height(72.dp))
                }
                else -> {
                    if (alerts.error != null) item { Text("Not updating: last successful check.") }
                    if (groups.isEmpty() && !unknown) item { EmptyState("No active alerts", good = alerts.error == null) }
                    // The three worst here; the rest are one tap away.
                    for (g in groups.take(3)) item(key = identity(g.first())) { AlertRow(g, "All alerts") { nav.navigate("alerts?plant=$plantId") } }
                }
            }
            item {
                TextButton(onClick = { nav.navigate("alerts?plant=$plantId") }, modifier = Modifier.heightIn(min = 48.dp), contentPadding = PaddingValues(0.dp)) {
                    Text(if ((groups?.size ?: 0) > 3) "All ${groups!!.size} active alerts" else "Alerts and history")
                }
            }
            item {
                PlainCard(spacing = 4.dp) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (r in listOf("Day", "Week", "Month")) {
                            FilterChip(selected = range == r, onClick = { range = r }, label = { Text(r) })
                        }
                    }
                    AnimatedContent(range == "Day", transitionSpec = { fade() }, label = "range") { day ->
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (day) {
                                DateArrows(date, today, onPrevious = { daysBack++ }, onNext = { daysBack-- })
                                DayChart(shownChart, dimChart, chart.error, Modifier.fillMaxWidth())
                            } else {
                                val modifier = Modifier.fillMaxWidth().height(260.dp)
                                if (shownBars != null) MutedOn(dimBars) { EnergyBars(shownBars, modifier.alpha(if (dimBars) OLD_ALPHA else 1f)) }
                                else Placeholder(energyData.error, modifier)
                            }
                        }
                    }
                }
            }
            item {
                PlainCard {
                    Text("Inverter power · today", style = MaterialTheme.typography.titleMedium)
                    val data = heatmap.value
                    if (data == null) {
                        Placeholder(heatmap.error, Modifier.fillMaxWidth().height(220.dp))
                    } else {
                        InverterChart(data, remember(data, todayChart) { poaFor(data, todayChart) })
                    }
                }
            }
            item {
                Card(onClick = { daysBack = 0; tab = "Heatmap" }, modifier = Modifier.fillMaxWidth(), colors = cardColors(), border = glassBorder()) {
                    HeatmapPreview(heatmap)
                }
            }
        }
    }
}

@Composable
private fun HeatmapPreview(loaded: Loaded<HeatmapResponse>) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Inverter heatmap · today", style = MaterialTheme.typography.titleMedium)
        val data = loaded.value
        val body = Modifier.fillMaxWidth().height(120.dp)
        when {
            data == null && loaded.error == null -> Skeleton(body)
            data == null -> Box(body, contentAlignment = Alignment.Center) { Text("Not loaded") }
            data.time.isEmpty() || data.inverters.isEmpty() ->
                Box(body, contentAlignment = Alignment.Center) { Text("No data for this day") }
            else -> Heatmap(
                data, showSource = false, sortWorstFirst = false,
                modifier = body.alpha(if (loaded.error != null || data.state == "stale") OLD_ALPHA else 1f),
            )
        }
    }
}

/** Irradiance of the same day, one value per heatmap slot; null when that day's graph is not loaded or has none. */
internal fun poaFor(heat: HeatmapResponse, chart: ChartResponse?): List<Double?>? {
    if (chart == null || chart.date != heat.date) return null
    val at = chart.time.withIndex().associate { it.value to it.index }
    return heat.time.map { t -> at[t]?.let { chart.poaWm2.getOrNull(it) } }.takeIf { p -> p.any { it != null } }
}

/** A skeleton while loading; the reason once loading has failed. */
@Composable
internal fun Placeholder(error: String?, modifier: Modifier) {
    if (error == null) Skeleton(modifier) else Box(modifier, contentAlignment = Alignment.Center) { NoValueYet(error) }
}

@Composable
private fun Kpis(p: Plant?, offline: Boolean) {
    if (p == null) {
        Text("The server sent no values for this plant.")
        return
    }
    val old = p.state == "stale" || p.state == "nodata"
    // While data is old a 0 is not a measurement, so it is shown as missing.
    fun real(v: Double?) = v.takeUnless { old && it == 0.0 }
    val online = p.invertersOnline.takeUnless { old && it == 0 }

    val dim = old || offline
    val big = MaterialTheme.typography.displaySmall
    PlainCard {
        if (old) Notice(clock(p.dataTime)?.let { "No data since $it" } ?: "No data today")
        Column(Modifier.alpha(if (dim) OLD_ALPHA else 1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // Weights without gaps, so the last column lines up in both rows; it is the widest for its label.
            Row(verticalAlignment = Alignment.Bottom) {
                Kpi("Power now", kw(real(p.powerKw)), Modifier.weight(1.7f), big, dim)
                Kpi("Energy today", energy(real(p.energyTodayKwh)), Modifier.weight(1.3f), dimmed = dim)
            }
            Row {
                Kpi("POA now", real(p.poaWm2)?.let { "${it.roundToInt()} W/m²" } ?: "—", Modifier.weight(if (p.pr == null) 1.7f else 1f), dimmed = dim)
                p.pr?.let { Kpi("PR", "${(it * 100).roundToInt()} %", Modifier.weight(0.7f), dimmed = dim) }
                Kpi("Inverters online", "${online ?: "—"}/${p.invertersTotal ?: "—"}", Modifier.weight(1.3f), dimmed = dim)
            }
        }
        if (p.source == "logger") LoggerChip(loggerNotice(p.loggerSince))
        if (p.skyVariable) NoteChip(CLOUDS_NOTICE)
    }
}

@Composable
internal fun DateArrows(date: LocalDate, today: LocalDate, onPrevious: () -> Unit, onNext: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onPrevious) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, "Previous day") }
        Text(
            (if (date == today) "Today · " else "") + date.format(DateTimeFormatter.ofPattern("EEE d MMM yyyy", Locale.US)),
            Modifier.weight(1f),
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.titleSmall,
        )
        IconButton(onClick = onNext, enabled = date < today) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "Next day") }
    }
}

private fun fade() = fadeIn(tween(Motion.SWITCH)) togetherWith fadeOut(tween(Motion.SWITCH))

/** The last data shown stays up, for the caller to dim, while what was asked for next is still loading. */
@Composable
internal fun <T> held(loaded: Loaded<T>): T? {
    val last = remember { Ref<T>() }
    loaded.value?.let { last.value = it }
    return loaded.value ?: last.value.takeIf { loaded.loading && loaded.error == null }
}

@Composable
private fun DayChart(value: ChartResponse?, dim: Boolean, error: String?, modifier: Modifier) {
    val tall = modifier.heightIn(min = 320.dp) // the skeleton and "no data" hold the graph's place
    if (value == null) {
        Placeholder(error, tall)
        return
    }
    // Keyed on the date: a new day fades in, a 60 s refresh of the same day does not flash.
    AnimatedContent(value, modifier.alpha(if (dim) OLD_ALPHA else 1f), transitionSpec = { fade() }, contentKey = { it.date }, label = "day") {
        if (it.state == "nodata" || it.time.isEmpty()) {
            Box(tall, contentAlignment = Alignment.Center) { Text("No data for this day") }
        } else {
            // In a page the height is unbounded and the graph sizes itself; full screen it fills.
            MutedOn(dim) { PowerChart(it, Modifier.fillMaxSize()) }
        }
    }
}

/** One entry per calendar day, so a day the server left out still shows as an empty slot. */
internal fun everyDay(days: List<EnergyDay>, start: LocalDate, span: Long): List<EnergyDay> {
    val byDate = days.associateBy { it.date }
    return (0 until span).map { start.plusDays(it).toString().let { d -> byDate[d] ?: EnergyDay(d) } }
}
