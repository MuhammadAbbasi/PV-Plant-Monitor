package com.example.pvmonitor.ui

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.TextButton
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.example.pvmonitor.data.Api
import com.example.pvmonitor.data.PlantsResponse
import com.example.pvmonitor.data.Session
import com.example.pvmonitor.logic.clock
import com.example.pvmonitor.push.CRITICAL_CHANNEL
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

private val afterLogout = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/** Critical alerts cannot reach the user: notifications off for the app, or that channel blocked. */
private fun notificationsOff(context: Context): Boolean {
    val manager = context.getSystemService(NotificationManager::class.java)
    return !manager.areNotificationsEnabled() ||
        manager.getNotificationChannel(CRITICAL_CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE
}

/** The app's settings page, or the channel's when only the channel is blocked. */
private fun notificationSettings(context: Context): Intent {
    val appOn = context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()
    // No channel extra for the app page: with it, Settings jumps to the channel, which has no app-wide switch.
    val intent = if (appOn) {
        Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_CHANNEL_ID, CRITICAL_CHANNEL)
    } else {
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
    }
    return intent.putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
}

@Composable
fun MoreScreen(
    session: Session,
    api: Api,
    plants: Loaded<PlantsResponse>,
    alertsError: String?,
    onRefresh: () -> Unit,
    onSignOut: () -> Unit,
) {
    val context = LocalContext.current
    val version = remember { context.packageManager.getPackageInfo(context.packageName, 0).versionName }
    val debuggable = context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0

    var muted by remember { mutableStateOf(notificationsOff(context)) }
    LifecycleResumeEffect(Unit) {
        muted = notificationsOff(context) // the user may be coming back from the system settings
        onPauseOrDispose {}
    }

    val sources = rememberDataSources(api)

    ScreenList(plants.loading, { onRefresh(); sources.refresh() }) {
        if (muted) {
            item {
                Card(
                    Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    ),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Notifications are off", style = MaterialTheme.typography.titleSmall)
                        Text("Critical alerts will not reach this phone.")
                        Button(
                            onClick = { context.startActivity(notificationSettings(context)) },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        ) { Text("Open settings") }
                    }
                }
            }
        }
        pollError(plants.error, alertsError, sources.error)?.let { item { ErrorBanner(it) { onRefresh(); sources.refresh() } } }
        item { Text("Data freshness", style = MaterialTheme.typography.titleMedium) }
        val list = plants.value?.plants
        if (list == null) item { NoValueYet(plants.error) }
        if (!list.isNullOrEmpty()) item {
            PlainCard(spacing = 16.dp) {
                for (p in list) {
                    val state = when {
                        plants.error != null -> "unknown" // the banner says why
                        p.state == "ok" -> "up to date"
                        p.state == "stale" -> "old data"
                        p.state == "night" -> "night"
                        else -> "no data"
                    }
                    SourceRow(Source(p.name, "Newest data ${clock(p.dataTime) ?: "none"}", state, warn = p.state == "stale" || p.state == "nodata"))
                }
            }
        }
        dataSources(sources)
        item {
            PlainCard {
                Text("App version $version", style = MaterialTheme.typography.titleSmall)
                Account.me.takeIf { it.name.isNotEmpty() }?.let {
                    Text("Signed in as ${it.name} · ${it.role}", style = MaterialTheme.typography.bodySmall)
                }
                Text(session.baseUrl, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(
                    onClick = { Updater.check(context, api, manual = true) },
                    enabled = !Updater.checking,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text(if (Updater.checking) "Checking…" else "Check for updates") }
                Updater.answer?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
            }
        }
        if (Updater.release != null) item { UpdateCard(api) }
        if (Account.me.admin) item { PeopleCard(api) }
        if (Account.me.admin) item { SetupCard(api) }
        item {
            OutlinedButton(
                onClick = {
                    val token = session.pushToken
                    val auth = session.basicHeader()
                    session.pushToken = null
                    // No alert text left in the shade or on the lock screen of a logged-out phone.
                    context.getSystemService(NotificationManager::class.java).cancelAll()
                    onSignOut() // first: an unreachable server must not stop the user from logging out
                    // Best effort, in a scope that outlives this screen.
                    if (token != null) afterLogout.launch { api.unregisterDevice(token, auth) }
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text("Log out") }
        }
        if (debuggable) {
            item {
                OutlinedButton(
                    onClick = { session.corruptPassword(); onRefresh() },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text("Corrupt saved password") }
            }
        }
    }
}
