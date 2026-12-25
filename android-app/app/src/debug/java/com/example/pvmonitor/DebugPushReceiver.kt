package com.example.pvmonitor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.example.pvmonitor.push.showPush

/**
 * Debug builds only: a push without FCM. The broadcast's string extras are the data map.
 * adb shell am broadcast -n com.example.pvmonitor/.DebugPushReceiver --es kind critical --es plant plant1
 */
class DebugPushReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val extras = intent.extras ?: return
        showPush(context, extras.keySet().associateWith { extras.getString(it).orEmpty() })
    }
}
