package com.example.pvmonitor.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.example.pvmonitor.data.Api
import com.example.pvmonitor.data.flag
import com.example.pvmonitor.data.number
import com.example.pvmonitor.data.text
import com.example.pvmonitor.logic.ageLabel
import com.example.pvmonitor.logic.clock
import com.example.pvmonitor.logic.secondsAgo

internal class Source(val name: String, val detail: String, val state: String, val warn: Boolean = false)

internal class DataSources(val rows: List<Source>, val error: String?, val refresh: () -> Unit)

/** A row whose own request fails says "unknown"; the screen's one banner is not repeated per row. */
private fun <T> row(name: String, loaded: Loaded<T>, read: (T) -> Source): Source {
    val value = loaded.value
    return when {
        loaded.error != null -> Source(name, "—", "unknown") // the screen's banner says why
        value == null -> Source(name, "Loading…", "")
        else -> read(value)
    }
}

@Composable
internal fun rememberDataSources(api: Api): DataSources {
    val (vcom, refreshVcom) = rememberPolled("vcom") { api.vcomStatus() }
    val (link, refreshLink) = rememberPolled("link") { api.linkStatus() }
    val (logger, refreshLogger) = rememberPolled("loggerFeed") { api.loggerFeed() }
    val (plant1, refreshPlant1) = rememberPolled("extraction:plant1") { api.refetchStatus("plant1") }
    val (plant2, refreshPlant2) = rememberPolled("extraction:plant2") { api.refetchStatus("plant2") }

    val extractions = listOf("plant1" to plant1, "plant2" to plant2).map { (id, loaded) ->
        row("Last extraction · ${plantName(id)}", loaded) {
            Source(
                "Last extraction · ${plantName(id)}", clock(it.lastSync) ?: "None today",
                if (it.isExtracting) "extracting now" else if (it.lastSync == null) "no data" else "done",
            )
        }
    }
    val rows = listOf(
        row("VCOM portal", vcom) {
            val status = it.status.text
            val down = status != "online"
            Source(
                "VCOM portal",
                if (down) "Down since ${clock(it.downSince.text) ?: "unknown time"}" else "Checked ${clock(it.lastChecked.text) ?: "—"}",
                status ?: "unknown", warn = down,
            )
        },
        row("Site link heartbeat", link) {
            val age = secondsAgo(it.lastHeartbeat.text)
            val old = age == null || age > 3600
            val status = it.status.text
            Source(
                "Site link heartbeat", "Last heartbeat ${age?.let(::ageLabel) ?: "never"}",
                if (age == null) "no data" else if (old) "old data" else status ?: "unknown", warn = old || status != "online",
            )
        },
        row("Logger4000 feed", logger) {
            val age = it.ageS.number?.toLong()
            val old = it.stale.flag != false
            Source("Logger4000 feed", "Last reading ${age?.let(::ageLabel) ?: "never"}", if (age == null) "no data" else if (old) "old data" else "up to date", warn = old)
        },
    ) + extractions

    val error = listOf(vcom, link, logger, plant1, plant2).firstNotNullOfOrNull { it.error }
    return DataSources(rows, error) { refreshVcom(); refreshLink(); refreshLogger(); refreshPlant1(); refreshPlant2() }
}

internal fun LazyListScope.dataSources(sources: DataSources) {
    item { Text("Data sources", style = MaterialTheme.typography.titleMedium) }
    item {
        PlainCard(spacing = 16.dp) { for (s in sources.rows) SourceRow(s) }
    }
}

/** What it is and its newest reading; the state on the right, in words. */
@Composable
internal fun SourceRow(s: Source) {
    Row(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(s.name, style = MaterialTheme.typography.titleSmall)
            Text(s.detail, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (s.warn) Icon(Icons.Filled.Warning, contentDescription = null, Modifier.size(16.dp), tint = WarningAmber)
        Text(s.state.replaceFirstChar { it.uppercase() }, style = MaterialTheme.typography.labelLarge)
    }
}
