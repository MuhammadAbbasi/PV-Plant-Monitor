package com.example.pvmonitor.ui

import android.os.SystemClock
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.example.pvmonitor.data.Alert
import com.example.pvmonitor.data.ApiResult
import com.example.pvmonitor.logic.ageLabel
import com.example.pvmonitor.logic.alertLines
import com.example.pvmonitor.logic.clock
import com.example.pvmonitor.logic.inverterRanges
import com.example.pvmonitor.logic.level
import com.example.pvmonitor.logic.plain
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

/** Old values are greyed this much: still 4.5:1 against cards in light and dark. */
const val OLD_ALPHA = 0.65f

val LoggerOrange = Color(0xFFF08A00)
val NoDataGrey = Color(0xFF9E9E9E)
val CriticalRed = Color(0xFFD32F2F)
val WarningAmber = Color(0xFFF9A825)
val OkGreen = Color(0xFF2E7D32)

/** The fixed red and green are too dark for icons on dark cards (3:1), and the grey too light on white ones. */
val criticalTint: Color @Composable get() = if (isSystemInDarkTheme()) Color(0xFFFF6B64) else CriticalRed
val okTint: Color @Composable get() = if (isSystemInDarkTheme()) Color(0xFF66BB6A) else OkGreen
val neutralTint: Color @Composable get() = MaterialTheme.colorScheme.outline

/** The amber is 2:1 on white cards: a darker one there keeps warning icons at 3:1 or better. */
val warningTint: Color @Composable get() = if (isSystemInDarkTheme()) WarningAmber else Color(0xFFB26A00)

/** Secondary text. On a dimmed card it takes the full text colour: the muted one would fall below 4.5:1. */
@Composable
fun mutedOn(dimmed: Boolean): Color =
    if (dimmed) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant

// Every role that shows is set: the ones left out are Material's purple. Green, with neutrals leaning the same way.
private val LightColors = lightColorScheme(
    primary = Color(0xFF1B6B3A), // about 6.5:1 on white, so green text and links stay readable on cards
    onPrimary = Color.White,
    primaryContainer = Color(0xFFCFEFD8), onPrimaryContainer = Color(0xFF00210F),
    secondary = Color(0xFF4A6351), onSecondary = Color.White,
    secondaryContainer = Color(0xFFD7EBDB), onSecondaryContainer = Color(0xFF0F2015),
    tertiary = Color(0xFFC2338F), onTertiary = Color.White,
    background = Color(0xFFF1F6F2), onBackground = Color(0xFF161D18),
    surface = Color(0xFFF1F6F2), onSurface = Color(0xFF161D18),
    surfaceVariant = Color(0xFFDBE5DD), onSurfaceVariant = Color(0xFF414A43),
    surfaceTint = Color(0xFF1B6B3A),
    surfaceContainerLowest = Color(0xFFFAFDFA), surfaceContainerLow = Color(0xFFFAFDFA),
    surfaceContainer = Color(0xFFE6EEE8), surfaceContainerHigh = Color(0xFFF6FAF7), surfaceContainerHighest = Color(0xFFDEE7E0),
    outline = Color(0xFF6B776E), outlineVariant = Color(0xFFC4CFC7),
)
private val DarkColors = darkColorScheme(
    primary = Color(0xFF8EDBA6), onPrimary = Color(0xFF003919),
    primaryContainer = Color(0xFF1F5132), onPrimaryContainer = Color(0xFFC6F2D2),
    secondary = Color(0xFFB9CCBC), onSecondary = Color(0xFF243528),
    secondaryContainer = Color(0xFF2C4534), onSecondaryContainer = Color(0xFFD5E8D8),
    tertiary = Color(0xFFF28CC8), onTertiary = Color(0xFF5A0E40),
    background = Color(0xFF0A1F14), onBackground = Color(0xFFE9F1EB),
    surface = Color(0xFF0A1F14), onSurface = Color(0xFFE9F1EB),
    surfaceVariant = Color(0xFF30453A), onSurfaceVariant = Color(0xFFC8D6CC),
    surfaceTint = Color(0xFF8EDBA6),
    surfaceContainerLowest = Color(0xFF06140D), surfaceContainerLow = Color(0xFF12281C),
    surfaceContainer = Color(0xFF10251A), surfaceContainerHigh = Color(0xFF1B3426), surfaceContainerHighest = Color(0xFF274334),
    outline = Color(0xFF89958C), outlineVariant = Color(0xFF3D4A41),
)

/** Lines that share a graph: fixed hues that stay apart from the status colours. Indigo, magenta, teal, violet, sky, slate. */
private val SeriesLight = longArrayOf(0xFF2F4BC9, 0xFFC2338F, 0xFF00897B, 0xFF8E3FD1, 0xFF0E8FD6, 0xFF5B6478)
private val SeriesDark = longArrayOf(0xFFB6C4FF, 0xFFF28CC8, 0xFF4DD0C0, 0xFFC9A2FF, 0xFF6CC4F5, 0xFFAEB4C4)

@Composable
fun seriesColor(i: Int): Color = Color((if (isSystemInDarkTheme()) SeriesDark else SeriesLight)[i.mod(SeriesLight.size)])

/** One of a family of lines in the same hue: [fraction] 0 is the darkest shade, 1 the lightest. */
fun shade(base: Color, fraction: Float): Color = lerp(lerp(base, Color.Black, 0.35f), lerp(base, Color.White, 0.45f), fraction)

/** Durations 1.6 apart (ms): a press, a tab or chip, a screen change, a graph drawing in. */
object Motion { const val PRESS = 120; const val SWITCH = 200; const val SCREEN = 320; const val DRAW = 520 }

/** For a graph that is dimmed as a whole: its muted text (axis, hints) takes the full colour, as [mutedOn] does. */
@Composable
fun MutedOn(dimmed: Boolean, content: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val text = LocalTextStyle.current
    MaterialTheme(if (dimmed) colors.copy(onSurfaceVariant = colors.onSurface) else colors) { ProvideTextStyle(text, content) }
}

// Four sizes only, so a screen reads in levels: hero 28, section 18, body 14, caption 12.
private val Type = Typography().let { t ->
    fun TextStyle.at(size: Int, line: Int, weight: FontWeight) =
        copy(fontSize = size.sp, lineHeight = line.sp, fontWeight = weight, letterSpacing = 0.sp)
    val hero: (TextStyle) -> TextStyle = { it.at(28, 36, FontWeight.Bold) }
    val caption: (TextStyle) -> TextStyle = { it.at(12, 16, FontWeight.Medium) }
    t.copy(
        displayLarge = hero(t.displayLarge), displayMedium = hero(t.displayMedium), displaySmall = hero(t.displaySmall),
        headlineLarge = hero(t.headlineLarge), headlineMedium = hero(t.headlineMedium), headlineSmall = hero(t.headlineSmall),
        titleLarge = t.titleLarge.at(18, 24, FontWeight.SemiBold), titleMedium = t.titleMedium.at(18, 24, FontWeight.SemiBold),
        titleSmall = t.titleSmall.at(14, 20, FontWeight.SemiBold),
        bodyLarge = t.bodyLarge.at(14, 20, FontWeight.Normal), bodyMedium = t.bodyMedium.at(14, 20, FontWeight.Normal),
        labelLarge = t.labelLarge.at(14, 20, FontWeight.Medium),
        bodySmall = caption(t.bodySmall), labelMedium = caption(t.labelMedium), labelSmall = caption(t.labelSmall),
    )
}

@Composable
fun GetTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors,
        typography = Type,
        content = content,
    )
}

/**
 * What the glass cards sit on: the background colour with three soft pools of light that show through them.
 * The pools are radial gradients, soft by nature, so nothing has to be blurred and nothing is redrawn while scrolling.
 */
@Composable
fun Modifier.ambient(): Modifier {
    val dark = isSystemInDarkTheme()
    val base = MaterialTheme.colorScheme.background
    // green, teal, a touch of sunlit olive: muted, and faint enough that text on a card keeps well over 4.5:1
    val pools = if (dark) listOf(Color(0x732FB36A), Color(0x521FA0A0), Color(0x47A8C23A))
    else listOf(Color(0x3D8FD9A8), Color(0x2E8FD0D0), Color(0x2ECFE39A))
    return drawBehind {
        drawRect(base)
        fun pool(color: Color, x: Float, y: Float, reach: Float) {
            val centre = Offset(size.width * x, size.height * y)
            val radius = size.maxDimension * reach
            drawCircle(Brush.radialGradient(listOf(color, Color.Transparent), centre, radius), radius, centre)
        }
        pool(pools[0], 0.05f, 0.06f, 0.55f)
        pool(pools[1], 1.0f, 0.42f, 0.5f)
        pool(pools[2], 0.15f, 1.0f, 0.5f)
    }
}

/** The edge of a glass card: light catching the top, fading down. */
@Composable
fun glassBorder(): BorderStroke = BorderStroke(1.dp, Brush.verticalGradient(
    if (isSystemInDarkTheme()) listOf(Color.White.copy(alpha = 0.25f), Color.White.copy(alpha = 0.05f))
    else listOf(Color.White, Color(0xFF1B6B3A).copy(alpha = 0.14f)),
))

// ---- polling ----

/** Last good response per screen, so a rotation or a tab change never blanks data the server once gave. */
class PollCache : ViewModel() {
    /** [error]: why the latest try failed, kept so a rotation or tab change cannot make old data look current. */
    class Entry(val value: Any?, val at: Long, var error: String? = null)

    val values = HashMap<Any, Entry>()

    /** Seconds since [key] was last fetched successfully: server ages keep growing while it is unreachable. */
    fun secondsSince(key: Any): Long = values[key]?.let { (SystemClock.elapsedRealtime() - it.at) / 1000 } ?: 0
}

class PollEnv(val cache: PollCache, val onUnauthorized: () -> Unit)

val LocalPollEnv = staticCompositionLocalOf<PollEnv> { error("no PollEnv") }

data class Loaded<T>(val value: T?, val error: String?, val loading: Boolean)

/**
 * Loads on entry, then every [intervalMs] while at least STARTED, and when the returned lambda is called.
 * A failure keeps the previous value; a 401 signs out. A null [key] loads nothing.
 */
@Composable
fun <T> rememberPolled(
    key: Any?,
    intervalMs: Long = 60_000,
    load: suspend () -> ApiResult<T>,
): Pair<Loaded<T>, () -> Unit> {
    val env = LocalPollEnv.current
    val owner = LocalLifecycleOwner.current
    val currentLoad by rememberUpdatedState(load)
    val trigger = remember(key) { Channel<Unit>(Channel.CONFLATED) }
    var state by remember(key) {
        val entry = key?.let { env.cache.values[it] }
        @Suppress("UNCHECKED_CAST")
        mutableStateOf(Loaded(entry?.value as T?, entry?.error, key != null))
    }

    LaunchedEffect(key, owner) {
        if (key == null) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            // Loaded less than an interval ago (tab or date switched back): show it and wait out the rest.
            // Not after a failure: then fetch at once, with the error still up until a load succeeds.
            env.cache.values[key]?.let {
                val left = intervalMs - (SystemClock.elapsedRealtime() - it.at)
                @Suppress("UNCHECKED_CAST")
                val value = it.value as T
                state = Loaded(value, it.error, it.error != null)
                if (it.error == null && left > 0) withTimeoutOrNull(left) { trigger.receive() }
            }
            while (true) {
                state = state.copy(loading = true)
                val result = currentLoad()
                env.cache.values[key]?.error = when (result) {
                    is ApiResult.Failed -> result.message
                    is ApiResult.Locked -> result.message
                    else -> null
                }
                state = when (result) {
                    is ApiResult.Ok -> {
                        env.cache.values[key] = PollCache.Entry(result.value, SystemClock.elapsedRealtime())
                        Loaded(result.value, null, false)
                    }
                    is ApiResult.Failed -> Loaded(state.value, result.message, false)
                    is ApiResult.Locked -> Loaded(state.value, result.message, false)
                    ApiResult.Unauthorized -> {
                        env.onUnauthorized()
                        Loaded(null, null, false)
                    }
                }
                withTimeoutOrNull(intervalMs) { trigger.receive() }
            }
        }
    }
    return state to {
        state = state.copy(loading = key != null)
        trigger.trySend(Unit)
        Unit
    }
}

// ---- shared widgets ----

/** Pull-to-refresh list used by every screen. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScreenList(
    loading: Boolean, onRefresh: () -> Unit, spacing: Dp = 16.dp,
    state: LazyListState = rememberLazyListState(), content: LazyListScope.() -> Unit,
) {
    var pulled by remember { mutableStateOf(false) } // background polls do not show the spinner
    LaunchedEffect(loading) { if (!loading) pulled = false }
    PullToRefreshBox(
        isRefreshing = pulled && loading,
        onRefresh = { pulled = true; onRefresh() },
        modifier = Modifier.fillMaxSize(),
    ) {
        ProvideTextStyle(MaterialTheme.typography.bodyMedium) {
            LazyColumn(
                // Capped and centred: on a tablet the cards do not stretch from edge to edge.
                Modifier.align(Alignment.TopCenter).fillMaxHeight().widthIn(max = 640.dp).fillMaxWidth(),
                state = state,
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(spacing),
                content = content,
            )
        }
    }
}

@Composable
fun cardColors() = CardDefaults.cardColors(
    // solid and neutral: the same colour on every card, wherever it sits on the backdrop
    containerColor = if (isSystemInDarkTheme()) Color(0xFF1E2421) else Color.White,
    contentColor = MaterialTheme.colorScheme.onSurface,
)

/** The one card of the app: same colour, radius and padding everywhere. */
@Composable
fun PlainCard(modifier: Modifier = Modifier, spacing: Dp = 8.dp, content: @Composable ColumnScope.() -> Unit) {
    Card(modifier.fillMaxWidth(), colors = cardColors(), border = glassBorder()) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(spacing), content = content)
    }
}

/** A measured value: the number is the hero, its unit is smaller and quiet. */
@Composable
fun Measure(value: String, style: TextStyle, modifier: Modifier = Modifier, dimmed: Boolean = false) {
    val muted = mutedOn(dimmed)
    val space = value.lastIndexOf(' ')
    Text(
        buildAnnotatedString {
            if (space < 0) {
                append(value)
            } else {
                append(value.substring(0, space))
                withStyle(SpanStyle(color = muted, fontSize = style.fontSize * 0.55f)) { append(value.substring(space)) }
            }
        },
        modifier,
        style = style.copy(fontFeatureSettings = "tnum"),
    )
}

/** Label over value. */
@Composable
fun Kpi(
    label: String, value: String, modifier: Modifier = Modifier,
    style: TextStyle = MaterialTheme.typography.titleLarge, dimmed: Boolean = false,
) {
    Column(modifier.semantics(mergeDescendants = true) {}) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = mutedOn(dimmed))
        Measure(value, style, dimmed = dimmed)
    }
}

/** A warning in a line: amber sign, text in the normal colour. */
@Composable
fun Notice(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(Icons.Filled.Warning, contentDescription = null, Modifier.size(20.dp), tint = warningTint)
        Text(text, style = MaterialTheme.typography.titleSmall)
    }
}

/** What a list shows before it has ever received data: a spinner or why there is none. Never "all OK". */
@Composable
fun NoValueYet(error: String?) {
    if (error == null) {
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) { repeat(2) { Skeleton(Modifier.fillMaxWidth().height(160.dp)) } }
    } else {
        Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
            Text("No data yet. Pull down to try again.", textAlign = TextAlign.Center)
        }
    }
}

/** Nothing to list. [good]: that is good news (no alerts), not missing data. */
@Composable
fun EmptyState(title: String, good: Boolean = false) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(
            if (good) Icons.Filled.CheckCircle else Icons.Filled.Info, contentDescription = null,
            Modifier.size(20.dp), tint = if (good) okTint else neutralTint,
        )
        Text(title, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** Placeholder with the final size while the first answer is on its way. */
@Composable
internal fun Skeleton(modifier: Modifier) {
    val pulse by rememberInfiniteTransition(label = "skeleton").animateFloat(
        0.35f, 0.8f, infiniteRepeatable(tween(700), RepeatMode.Reverse), label = "pulse",
    )
    Box(
        modifier
            .graphicsLayer { alpha = pulse }
            .background(MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.shapes.medium)
            .semantics { contentDescription = "Loading" },
    )
}

/** Why a shell screen may be showing old figures: the plants poll, else the alerts poll, else a data source. */
fun pollError(plantsError: String?, alertsError: String?, sourcesError: String? = null): String? =
    plantsError ?: alertsError?.let { "Alerts not updating. $it" }
        ?: sourcesError?.let { "Some data sources are not updating. $it" }

@Composable
fun AgeChip(ageS: Long?, state: String) {
    val night = state == "night"
    val stale = state == "stale"
    Surface(
        shape = MaterialTheme.shapes.small,
        color = when {
            stale -> WarningAmber
            else -> MaterialTheme.colorScheme.surfaceVariant
        },
        contentColor = if (stale) Color.Black else MaterialTheme.colorScheme.onSurfaceVariant,
    ) {
        Row(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (stale) Icon(Icons.Filled.Warning, "Old data", Modifier.padding(end = 4.dp).size(14.dp))
            Text(
                when {
                    night -> "Night"
                    ageS == null -> "No data"
                    else -> "Updated ${ageLabel(ageS)}"
                },
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
            )
        }
    }
}

@Composable
fun ErrorBanner(message: String, onRetry: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Row(Modifier.padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.Warning, contentDescription = "Error")
            Text(message, Modifier.weight(1f).padding(horizontal = 16.dp, vertical = 8.dp))
            TextButton(onClick = onRetry, colors = ButtonDefaults.textButtonColors(contentColor = LocalContentColor.current)) {
                Text("Retry")
            }
        }
    }
}

fun severityLabel(severity: String) = when (severity) {
    "red" -> "Critical"
    "yellow" -> "Warning"
    else -> "Info"
}

/** Shape and colour both differ per severity. */
@Composable
fun SeverityIcon(severity: String) {
    val (icon, tint) = when (severity) {
        "red" -> Icons.Filled.Warning to criticalTint
        "yellow" -> Icons.Filled.Info to warningTint
        else -> Icons.Filled.Build to neutralTint
    }
    Icon(icon, contentDescription = severityLabel(severity), tint = tint)
}

fun plantName(id: String) = id.replaceFirstChar { it.uppercase() }

/** One line of the message until tapped; tapped, the whole message and where it leads. */
@Composable
fun AlertRow(alerts: List<Alert>, openLabel: String, actions: (@Composable () -> Unit)? = null, onOpen: () -> Unit) {
    val alert = alerts.first() // a group differs only by inverter, or for alerts to read also by time and value
    var expanded by rememberSaveable(alert.plant, alert.id, alert.tripTime) { mutableStateOf(false) }
    val message = remember(alerts) { if (alerts.all { it.message == alert.message }) plain(alert.message) else "" }
    // merged from alerts raised at different times or with different readings: each one is listed when the card is open
    val lines = remember(alerts) { if (alerts.all { it.message == alert.message && it.tripTime == alert.tripTime }) emptyList() else alertLines(alerts) }
    Card(onClick = { expanded = !expanded }, modifier = Modifier.fillMaxWidth(), colors = cardColors(), border = glassBorder()) {
        Row(Modifier.padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = if (expanded) 4.dp else 16.dp)) {
            SeverityIcon(alert.level)
            Column(Modifier.padding(start = 16.dp).weight(1f).animateContentSize()) {
                Text(
                    listOfNotNull(plantName(alert.plant), alerts.mapNotNull { it.inverter }.distinct().let { inv ->
                        when { alerts.size == 1 -> alert.inverter; inv.size > 1 -> "${inv.size} inverters"; else -> "${alerts.size} alerts" }
                    }).joinToString(" · "),
                    style = MaterialTheme.typography.titleSmall,
                )
                if (alerts.size > 1) Text(inverterRanges(alerts.mapNotNull { it.inverter }), style = MaterialTheme.typography.bodySmall)
                Text(alert.type.replace('_', ' ').replaceFirstChar { it.uppercase() }, fontWeight = FontWeight.SemiBold)
                Text(
                    "since ${clock(alert.tripTime) ?: "unknown time"}" +
                        (clock(alert.recoveryTime)?.let { " · recovered $it" } ?: ""),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (message.isNotBlank()) {
                    Text(
                        message, Modifier.padding(top = 4.dp),
                        maxLines = if (expanded) Int.MAX_VALUE else 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                if (lines.isNotEmpty()) {
                    if (expanded) for (line in lines) Text(line, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall)
                    else Text("${lines.size} alerts · tap for each one", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (expanded) TextButton(onClick = onOpen, contentPadding = PaddingValues(0.dp)) { Text(openLabel) }
                actions?.invoke()
            }
        }
    }
}
