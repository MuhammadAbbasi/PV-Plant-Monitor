package com.example.pvmonitor.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.example.pvmonitor.data.PlantReads
import com.example.pvmonitor.logic.READ_PENDING
import com.example.pvmonitor.logic.clock
import com.example.pvmonitor.logic.readStatusText
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.pvmonitor.data.Api
import com.example.pvmonitor.data.ApiResult
import com.example.pvmonitor.logic.plantNow
import com.example.pvmonitor.logic.refetchFinished
import com.example.pvmonitor.logic.serverTime
import java.time.LocalDateTime
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * One plant's on-demand extraction. The state lives in a ViewModel, so a tab change or rotation keeps it; the
 * polling is [follow], which the screen runs only while it is visible.
 */
class Refetch : ViewModel() {
    var running by mutableStateOf(false)
        private set
    var message by mutableStateOf<String?>(null)
        private set

    /** An extraction is running and the screen should [follow] it. */
    var following by mutableStateOf(false)
        private set

    /** Server time the awaited data must be newer than; null when the extraction was not started here. */
    private var since: LocalDateTime? = null
    private var deadline = 0L // wall clock, so it keeps counting while the screen is away

    /** Above zero: new data arrived and the screen has not reloaded it yet. */
    var finished by mutableIntStateOf(0)

    /** Counts the reloads after a fetch, for a tab that holds data of its own. */
    var reloads by mutableIntStateOf(0)

    /** Set by a tap: show the answer once. */
    var reveal by mutableStateOf(false)

    fun start(api: Api, plant: String, onUnauthorized: () -> Unit) {
        if (running) return // set before anything suspends: a double tap cannot send two POSTs
        running = true
        reveal = true
        message = "Connecting with the server"
        viewModelScope.launch {
            val tapped = plantNow().withNano(0)
            when (val r = api.refetch(plant)) {
                is ApiResult.Ok -> when {
                    r.value.busy -> extracting(plant, r.value.etaS, null)
                    !r.value.started -> stop("The read did not start. Try again.")
                    // The server's own clock when it answered: a phone that runs fast cannot hide the new data.
                    else -> extracting(plant, r.value.etaS, serverTime(r.value.generatedAt) ?: tapped)
                }
                is ApiResult.Failed -> stop("Could not start the read. Try again.")
                is ApiResult.Locked -> stop(r.message)
                ApiResult.Unauthorized -> {
                    stop(null)
                    onUnauthorized()
                }
            }
        }
    }

    /** When the screen opens: take over an extraction that is already running. */
    suspend fun check(api: Api, plant: String) {
        if (running) return
        val status = (api.refetchStatus(plant) as? ApiResult.Ok)?.value ?: return
        if (running || !status.isExtracting) return
        running = true
        extracting(plant, null, null)
    }

    suspend fun follow(api: Api, plant: String, onUnauthorized: () -> Unit) {
        while (following) {
            delay(5_000)
            when (val r = api.refetchStatus(plant)) {
                is ApiResult.Ok -> if (refetchFinished(r.value.isExtracting, r.value.lastSync, since)) {
                    finished++
                    return stop(if (since == null) "Read finished" else "New data received")
                } else r.value.step?.let { message = it }     // the step the server is on
                ApiResult.Unauthorized -> {
                    stop(null)
                    return onUnauthorized()
                }
                else -> {} // a lost connection: keep asking until the time limit
            }
            if (System.currentTimeMillis() > deadline) return stop("No new data yet. The portal may have none.")
        }
    }

    private fun extracting(plant: String, etaS: Int?, from: LocalDateTime?) {
        val eta = etaS ?: if (plant == "plant1") 120 else 30
        message = (if (from == null) "A read is already running" else "Reading") + " · about " + if (eta >= 60) "${(eta + 30) / 60} min" else "$eta s"
        // Three times the usual duration, then the wait ends: it used to sit there for 15 minutes.
        deadline = System.currentTimeMillis() + maxOf(3 * eta, 180) * 1000L
        since = from
        following = true
    }

    private fun stop(text: String?) {
        message = text
        following = false
        running = false
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun FetchNewData(fetch: Refetch, api: Api, plant: String) {
    val env = LocalPollEnv.current
    // The button ends the page: without this, what it answers would appear below the screen.
    val view = remember { BringIntoViewRequester() }
    LaunchedEffect(fetch.reveal) {
        if (!fetch.reveal) return@LaunchedEffect
        withFrameNanos {} // after the status line has its place
        view.bringIntoView()
        fetch.reveal = false
    }
    Column(Modifier.bringIntoViewRequester(view), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(
            onClick = { fetch.start(api, plant, env.onUnauthorized) },
            enabled = !fetch.running && Account.me.can("read"),
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text(if (plant == "plant1") "Read VCOM now" else "Read new data") }
        if (fetch.running) LinearProgressIndicator(Modifier.fillMaxWidth())
        fetch.message?.let { StepText(it, fetch.running, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, MaterialTheme.typography.bodyMedium) }
        if (plant == "plant1") {
            // Trackers and Logger4000 arrive by themselves: their manual reads stay folded away.
            var more by rememberSaveable { mutableStateOf(false) }
            TextButton(onClick = { more = !more }, modifier = Modifier.align(Alignment.CenterHorizontally).heightIn(min = 48.dp)) {
                Text(if (more) "Hide other sources" else "Trackers and Logger4000")
            }
            AnimatedVisibility(more) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { PlantPcReads(api, reveal = { fetch.reveal = true }) { fetch.finished++ } }
            }
        }
    }
}

/** The step a read is on: a new step rolls up from below, and dots move after it while the read is [working]. */
@Composable
internal fun StepText(
    text: String, working: Boolean, modifier: Modifier = Modifier,
    style: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.bodySmall, color: androidx.compose.ui.graphics.Color = androidx.compose.ui.graphics.Color.Unspecified,
) {
    var dots by remember { mutableIntStateOf(0) }
    LaunchedEffect(working) { while (working) { delay(400); dots = (dots + 1) % 4 } }
    AnimatedContent(text, modifier, transitionSpec = {
        (slideInVertically { it } + fadeIn()) togetherWith (slideOutVertically { -it } + fadeOut())
    }, label = "step") { shown ->
        Text(shown.trimEnd('…', '.') + if (working) " " + ".".repeat(dots) else "", style = style, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * "Read now" for the two sources the Plant 1 plant PC sends by itself: trackers (every 30 min) and Logger4000
 * (every 5 min). The server keeps each command's state, so nothing is held here beyond the last answer.
 */
@Composable
internal fun PlantPcReads(
    api: Api, reveal: () -> Unit,
    sources: List<Pair<String, String>> = listOf("tracker" to "Trackers", "logger" to "Logger4000"), onNewData: () -> Unit,
) {
    val env = LocalPollEnv.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val newData by rememberUpdatedState(onNewData)
    var reads by remember { mutableStateOf<PlantReads?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var sending by remember { mutableStateOf(false) }

    fun take(r: ApiResult<PlantReads>, failed: String?) {
        when (r) {
            is ApiResult.Ok -> {
                val before = reads
                // a read that was under way and is now done brought new data
                if (listOf(before?.tracker to r.value.tracker, before?.logger to r.value.logger)
                        .any { (old, new) -> old?.status in READ_PENDING && new?.status == "done" }) newData()
                reads = r.value
                error = null
            }
            ApiResult.Unauthorized -> env.onUnauthorized()
            is ApiResult.Locked -> error = r.message
            is ApiResult.Failed -> error = failed // a missed poll says nothing: the last state stays
        }
    }
    val pending = reads?.let { it.tracker?.status in READ_PENDING || it.logger?.status in READ_PENDING } == true
    LaunchedEffect(pending, owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                take(api.reads(), null)
                delay(if (pending) 3_000 else 30_000)
            }
        }
    }

    val state = reads
    if (state != null && !state.agentOnline) {
        // the scheduled readings come from other programs on that PC: only "Read now" needs this service
        Text("SCADA PC command service offline" + (clock(state.agentSeen)?.let { " since $it" } ?: "") +
            ". Scheduled readings still arrive; Read now cannot reach it.",
            color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
    // One row per source: its name, how the last read went, and the button to read again.
    PlainCard(Modifier.semantics { liveRegion = LiveRegionMode.Polite }, spacing = 4.dp) {
        for ((source, name) in sources) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val read = if (source == "tracker") state?.tracker else state?.logger
            Column(Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.titleSmall)
                StepText(
                    readStatusText(read?.status, read?.message, read?.updated) ?: "Not read from here yet", read?.status in READ_PENDING,
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OutlinedButton(
                onClick = {
                    sending = true
                    scope.launch {
                        take(api.read(source), "Could not send the request. Try again.")
                        sending = false
                        reveal() // the answer appears in the row, at the end of the page
                    }
                },
                enabled = Account.me.can("read") && state != null && !sending && read?.status !in READ_PENDING,
                modifier = Modifier.heightIn(min = 48.dp),
            ) { Text(if (read?.status in READ_PENDING) "Reading" else "Read now") }
        }
        if (sources.any { (if (it.first == "tracker") state?.tracker else state?.logger)?.status in READ_PENDING }) LinearProgressIndicator(Modifier.fillMaxWidth())
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
    }
}
