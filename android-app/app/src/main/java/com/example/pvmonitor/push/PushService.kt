// ponytail: the token API (deprecated since messaging 26 in favour of installation ids): the server sends to tokens.
@file:Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")

package com.example.pvmonitor.push

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.example.pvmonitor.MainActivity
import com.example.pvmonitor.R
import com.example.pvmonitor.data.Api
import com.example.pvmonitor.data.Session
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

const val CRITICAL_CHANNEL = "critical"
const val RECOVERED_CHANNEL = "recovered"

internal data class PushSpec(val channel: String, val id: Int, val title: String, val body: String)

/** The decisions about one FCM data map. Pure, so it is unit-tested. Any key may be missing. */
internal fun pushSpec(data: Map<String, String>): PushSpec {
    val recovered = data["kind"] == "recovered" // anything else, unknown included, is treated as critical
    val title = data["title"].orEmpty().ifBlank { if (recovered) "Alert recovered" else "Plant alert" }
    val alertId = data["alert_id"].orEmpty()
    val body = data["body"].orEmpty()
    return PushSpec(
        channel = if (recovered) RECOVERED_CHANNEL else CRITICAL_CHANNEL,
        // Same alert -> same id, so a re-send or its recovery replaces the notification instead of adding one.
        // ponytail: without an alert_id (grouped summaries) only an identical push replaces; its recovery,
        // whose text differs, is a second notification.
        id = if (alertId.isEmpty()) "$title\n$body".hashCode() else (data["plant"].orEmpty() + alertId).hashCode(),
        title = title,
        body = body,
    )
}

/** Idempotent. Called at app start and before every notification (FCM can start the process without the UI). */
fun createChannels(context: Context) {
    val critical = NotificationChannel(CRITICAL_CHANNEL, "Critical alerts", NotificationManager.IMPORTANCE_HIGH)
    critical.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
    val recovered = NotificationChannel(RECOVERED_CHANNEL, "Recovered", NotificationManager.IMPORTANCE_LOW)
    context.getSystemService(NotificationManager::class.java).createNotificationChannels(listOf(critical, recovered))
}

fun showPush(context: Context, data: Map<String, String>) {
    // A log out whose unregister never reached the server must still mean silence.
    // A store that cannot be read says nothing about a log out: then show it.
    val signedIn = try { Session(context, mayReset = false).isLoggedIn } catch (e: Exception) { true }
    if (!signedIn) return
    createChannels(context)
    val spec = pushSpec(data)
    val open = Intent(context, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        .putExtra("plant", data["plant"].orEmpty())
        .putExtra("origin", data["origin"].orEmpty())
    val notification = Notification.Builder(context, spec.channel)
        .setSmallIcon(R.drawable.ic_stat_alert)
        .setContentTitle(spec.title)
        .setContentText(spec.body)
        .setStyle(Notification.BigTextStyle().bigText(spec.body))
        .setContentIntent(
            // Request code = id: each notification keeps its own extras.
            PendingIntent.getActivity(
                context, spec.id, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            ),
        )
        .setAutoCancel(true)
        .setVisibility(Notification.VISIBILITY_PUBLIC)
        // On purpose: a critical sent again may sound again; a recovery is silent because its channel is LOW.
        .setOnlyAlertOnce(false)
        .build()
    // Without the permission this is silently dropped by the system.
    context.getSystemService(NotificationManager::class.java).notify(spec.id, notification)
}

private val registration = CoroutineScope(SupervisorJob() + Dispatchers.IO)

/** A failure is ignored: the next app start or log in tries again. */
private fun register(context: Context, token: String) {
    val session = try { Session(context, mayReset = false) } catch (e: Exception) { return }
    session.pushToken = token
    if (session.isLoggedIn) registration.launch { Api(session).registerDevice(token) }
}

/** After a log in and on each app start while logged in. */
fun registerPush(context: Context) {
    val app = context.applicationContext
    // No token (no Play services, no network) is not an error: nothing to show, nothing to do.
    FirebaseMessaging.getInstance().token.addOnSuccessListener { register(app, it) }
}

class PushService : FirebaseMessagingService() {
    override fun onNewToken(token: String) = register(this, token)

    override fun onMessageReceived(message: RemoteMessage) = showPush(this, message.data)
}
