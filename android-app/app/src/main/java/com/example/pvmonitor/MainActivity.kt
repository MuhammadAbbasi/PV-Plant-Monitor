package com.example.pvmonitor

import android.Manifest
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.example.pvmonitor.data.Api
import com.example.pvmonitor.data.ApiResult
import com.example.pvmonitor.data.Me
import com.example.pvmonitor.ui.Account
import com.example.pvmonitor.data.Session
import com.example.pvmonitor.push.createChannels
import com.example.pvmonitor.push.registerPush
import com.example.pvmonitor.logic.level
import com.example.pvmonitor.logic.open
import com.example.pvmonitor.ui.ActionsScreen
import com.example.pvmonitor.ui.AgeChip
import com.example.pvmonitor.ui.AlertsScreen
import com.example.pvmonitor.ui.CriticalRed
import com.example.pvmonitor.ui.GetTheme
import com.example.pvmonitor.ui.LocalPollEnv
import com.example.pvmonitor.ui.LoginScreen
import com.example.pvmonitor.ui.MoreScreen
import com.example.pvmonitor.ui.Motion
import com.example.pvmonitor.ui.PlantScreen
import com.example.pvmonitor.ui.chartFullScreen
import com.example.pvmonitor.ui.PlantsScreen
import com.example.pvmonitor.ui.PollCache
import com.example.pvmonitor.ui.PollEnv
import com.example.pvmonitor.ui.SummaryScreen
import com.example.pvmonitor.ui.UpdateEffects
import com.example.pvmonitor.ui.Updater
import com.example.pvmonitor.ui.WarningAmber
import com.example.pvmonitor.ui.ambient
import com.example.pvmonitor.ui.plantName
import com.example.pvmonitor.ui.rememberPolled

private const val ALERTS_ROUTE = "alerts?plant={plant}&origin={origin}"
private const val PLANT_ROUTE = "plant/{id}"
private const val PENDING = "pending_route"

class MainActivity : ComponentActivity() {
    private val cache: PollCache by viewModels()
    private var pendingRoute by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Updater.cleanUp(this)
        val session = Session(this)
        createChannels(this)
        if (savedInstanceState == null) {
            // Recents replays the intent of the tap that first opened the task: don't follow it twice.
            if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) pendingRoute = alertsRoute(intent)
        } else {
            pendingRoute = savedInstanceState.getString(PENDING)
        }
        if (session.isLoggedIn) registerPush(this) // on every start: registering again is harmless
        setContent {
            GetTheme { App(session, cache, pendingRoute) { pendingRoute = null } }
        }
    }

    /** A notification tap with the app already running. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        alertsRoute(intent)?.let { pendingRoute = it }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(PENDING, pendingRoute)
    }

    /** Where a tapped notification leads; null for any other intent. */
    private fun alertsRoute(intent: Intent): String? {
        if (!intent.hasExtra("plant")) return null
        val query = listOf("plant", "origin").mapNotNull { key ->
            intent.getStringExtra(key)?.takeIf { it.isNotBlank() }?.let { "$key=${Uri.encode(it)}" }
        }
        return if (query.isEmpty()) "alerts" else query.joinToString("&", prefix = "alerts?")
    }
}

/** Android 13+: one line of why, then the system prompt. Once per install, on the first signed-in screen. */
@Composable
private fun AskNotifications(session: Session) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
    val context = LocalContext.current
    var ask by rememberSaveable {
        mutableStateOf(
            !session.askedNotifications &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED,
        )
    }
    // Registered even after the dialog closes, or the answer would have nowhere to go.
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    if (!ask) return
    fun done() {
        session.askedNotifications = true
        ask = false
    }
    AlertDialog(
        onDismissRequest = ::done,
        title = { Text("Notifications") },
        text = { Text("Allow notifications to be warned when a plant has a critical alert.") },
        confirmButton = {
            TextButton(onClick = { done(); request.launch(Manifest.permission.POST_NOTIFICATIONS) }) { Text("Continue") }
        },
        dismissButton = { TextButton(onClick = ::done) { Text("Not now") } },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun App(session: Session, cache: PollCache, pending: String?, onOpened: () -> Unit) {
    val nav = rememberNavController()
    val api = remember { Api(session) }
    val start = rememberSaveable { if (session.isLoggedIn) "plants" else "login" }
    val entry by nav.currentBackStackEntryAsState()
    val route = entry?.destination?.route
    val signedIn = route != null && route != "login"

    val signOut: () -> Unit = {
        session.clear()
        Updater.reset()
        cache.values.clear()
        nav.navigate("login") {
            popUpTo(nav.graph.id) { inclusive = true }
            launchSingleTop = true
        }
    }
    val context = LocalContext.current
    var notice by rememberSaveable { mutableStateOf<String?>(null) }
    val forcedSignOut: () -> Unit = { // the server refused the credentials
        context.getSystemService(NotificationManager::class.java).cancelAll()
        notice = "You were signed out. Sign in again."
        signOut()
    }

    fun openTab(tab: String) = nav.navigate(tab) {
        popUpTo("plants")
        launchSingleTop = true
    }

    // A tapped notification waits here until signed in: log in is never skipped.
    LaunchedEffect(pending, signedIn) {
        if (pending == null || !signedIn) return@LaunchedEffect
        nav.navigate(pending) {
            popUpTo("plants")
            launchSingleTop = true
        }
        onOpened()
    }
    if (signedIn) {
        AskNotifications(session)
        UpdateEffects(api)
    }

    CompositionLocalProvider(LocalPollEnv provides PollEnv(cache, forcedSignOut)) {
        // Shared by the top bar and the screens, so they are polled once.
        val (plants, refreshPlants) = rememberPolled("plants".takeIf { signedIn }) { api.plants() }
        val (alerts, refreshAlerts) = rememberPolled("alerts".takeIf { signedIn }) { api.alerts() }
        // With every alerts poll: a permission an admin changes reaches the phone within the minute.
        LaunchedEffect(signedIn, alerts.value) {
            if (!signedIn) Account.me = Me() else (api.me() as? ApiResult.Ok)?.let { Account.me = it.value }
        }
        val refreshAll = { refreshPlants(); refreshAlerts() }
        val openPlant: (String) -> Unit = { id -> if (id.isNotBlank()) nav.navigate("plant/$id") }

        Scaffold(
            modifier = Modifier.ambient(), containerColor = Color.Transparent,
            contentColor = MaterialTheme.colorScheme.onBackground,   // without it, text outside a card is black
            topBar = {
                if (!signedIn || chartFullScreen) return@Scaffold
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent, scrolledContainerColor = Color.Transparent),
                    title = {
                        Text(
                            when {
                                route == "summary" -> "Summary"
                                route == "actions" -> "Actions"
                                route == "more" -> "Status"
                                route == ALERTS_ROUTE -> "Alerts"
                                route == PLANT_ROUTE -> plantName(entry?.arguments?.getString("id").orEmpty())
                                else -> "Plants"
                            },
                        )
                    },
                    navigationIcon = {
                        if (route == ALERTS_ROUTE || route == PLANT_ROUTE) {
                            // A second quick tap must not pop the start destination and leave a blank app.
                            IconButton(onClick = { if (nav.previousBackStackEntry != null) nav.popBackStack() }) {
                                Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
                            }
                        }
                    },
                    actions = {
                        // On a plant's own page the chip is about that plant.
                        val here = entry?.arguments?.getString("id").takeIf { route == PLANT_ROUTE }
                        val all = plants.value?.plants.orEmpty()
                        val list = all.filter { here == null || it.id == here }
                        // Night plants age by design; show the oldest of the others.
                        val age = (list.filter { it.state != "night" }.ifEmpty { list })
                            .mapNotNull { it.ageS }.maxOrNull()
                        if (plants.value != null || plants.error != null) {
                            AgeChip(
                                age?.plus(cache.secondsSince("plants")),
                                when {
                                    plants.error != null -> "stale"
                                    list.any { it.state == "stale" || it.state == "nodata" } -> "stale"
                                    list.isNotEmpty() && list.all { it.state == "night" } -> "night"
                                    else -> "ok"
                                },
                            )
                        }
                        val red = alerts.value?.active?.count { it.level == "red" && it.open }
                        // Failing poll, never loaded, or a plant whose alerts the server does not know.
                        val incomplete = red == null || alerts.error != null || all.any { it.alerts == null }
                        IconButton(onClick = { nav.navigate("alerts") { launchSingleTop = true } }) {
                            BadgedBox(
                                badge = {
                                    // No badge means "all fine", so it is only absent when that is known.
                                    if (incomplete) {
                                        Badge(containerColor = WarningAmber, contentColor = Color.Black) {
                                            Text(if (red == null) "?" else if (red > 0) "$red!" else "!")
                                        }
                                    } else if (red > 0) {
                                        Badge(containerColor = CriticalRed, contentColor = Color.White) { Text("$red") }
                                    }
                                },
                            ) {
                                Icon(
                                    Icons.Filled.Notifications,
                                    when {
                                        red == null -> "Alerts, count not available"
                                        incomplete -> "Alerts incomplete or not updating, $red critical at the last check"
                                        else -> "Alerts, $red critical active"
                                    },
                                )
                            }
                        }
                    },
                )
            },
            bottomBar = {
                // A phone on its side has room for either this bar or the heatmap; the back arrow stays.
                val config = LocalConfiguration.current
                val lowPlantPage = route == PLANT_ROUTE && config.smallestScreenWidthDp < 600 &&
                    config.orientation == Configuration.ORIENTATION_LANDSCAPE
                if (!signedIn || chartFullScreen || lowPlantPage) return@Scaffold
                NavigationBar(containerColor = Color.White.copy(alpha = if (isSystemInDarkTheme()) 0.06f else 0.5f), tonalElevation = 0.dp) {
                    for ((tab, label, icon) in listOf(
                        Triple("plants", "Plants", Icons.Filled.Home),
                        Triple("actions", "Actions", Icons.Filled.Build),
                        Triple("summary", "Summary", Icons.AutoMirrored.Filled.List),
                        Triple("more", "Status", Icons.Filled.Info),
                    )) {
                        NavigationBarItem(
                            selected = route == tab || (tab == "plants" && route == PLANT_ROUTE),
                            onClick = { openTab(tab) },
                            icon = { Icon(icon, contentDescription = null) },
                            label = { Text(label) },
                        )
                    }
                }
            },
        ) { insets ->
            NavHost(
                nav, startDestination = start, Modifier.padding(insets).consumeWindowInsets(insets),
                enterTransition = { fadeIn(tween(Motion.SCREEN)) + slideInHorizontally(tween(Motion.SCREEN)) { it / 10 } },
                exitTransition = { fadeOut(tween(Motion.SWITCH)) },
                popEnterTransition = { fadeIn(tween(Motion.SCREEN)) + slideInHorizontally(tween(Motion.SCREEN)) { -it / 10 } },
                popExitTransition = { fadeOut(tween(Motion.SWITCH)) + slideOutHorizontally(tween(Motion.SWITCH)) { it / 10 } },
            ) {
                composable("login") {
                    LoginScreen(session, notice, onSignedIn = {
                        notice = null
                        registerPush(context)
                        nav.navigate("plants") { popUpTo("login") { inclusive = true } }
                    })
                }
                composable("plants") { PlantsScreen(api, plants, alerts.error, refreshAll, openPlant) }
                composable("actions") { ActionsScreen(alerts, api, plants.value?.plants.orEmpty().map { it.id }, refreshAll, openPlant) }
                composable("summary") { SummaryScreen(api, plants, alerts, refreshAll, openPlant) }
                composable("more") { MoreScreen(session, api, plants, alerts.error, refreshAll, signOut) }
                composable(
                    ALERTS_ROUTE,
                    arguments = listOf("plant", "origin").map {
                        navArgument(it) { type = NavType.StringType; nullable = true; defaultValue = null }
                    },
                ) { e ->
                    val plant = e.arguments?.getString("plant")
                    val origin = e.arguments?.getString("origin")
                    // A plant filter asks the server, so that plant gets its own full history.
                    val (own, refreshOwn) = rememberPolled(plant?.let { "alerts:$it" }) { api.alerts(plant) }
                    AlertsScreen(
                        api, if (plant == null) alerts else own,
                        plants.value?.plants.orEmpty(),
                        { refreshAll(); refreshOwn() },
                        plant, origin, openPlant,
                    )
                }
                composable(PLANT_ROUTE) { e -> PlantScreen(e.arguments?.getString("id").orEmpty(), nav, api, plants, refreshAll) }
            }
        }
    }
}
