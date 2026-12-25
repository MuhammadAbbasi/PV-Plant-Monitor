package com.example.pvmonitor.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LifecycleStartEffect
import com.example.pvmonitor.data.Api
import com.example.pvmonitor.data.ApiResult
import com.example.pvmonitor.data.AppInfo
import com.example.pvmonitor.logic.checkDue
import com.example.pvmonitor.logic.updateAvailable
import java.io.File
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch

enum class Phase { OFFERED, DOWNLOADING, FAILED, READY }

/**
 * The one update of the process, so a rotation or a tab change neither restarts nor doubles a download.
 * ponytail: lives and dies with the process. Android killing the app mid-way means tapping Update again.
 */
object Updater {
    /** The newer release, or null when none is known. */
    var release by mutableStateOf<AppInfo?>(null)
        private set
    var phase by mutableStateOf(Phase.OFFERED)
        private set
    var progress by mutableFloatStateOf(0f)
        private set
    var checking by mutableStateOf(false)
        private set
    /** What a manual check found, when it found no update. */
    var answer by mutableStateOf<String?>(null)
        private set
    /** A download just finished: open the installer once, as soon as the app is in front. */
    var installNow by mutableStateOf(false)
    var askPermission by mutableStateOf(false)

    private val scope = MainScope()
    private var job: Job? = null
    private var checkedAt: Long? = null
    private var cleaned = false

    private fun folder(context: Context) = File(context.cacheDir, "update") // the only folder res/xml/file_paths.xml exposes
    private fun apk(context: Context) = File(folder(context), "PV-Monitor.apk")

    private fun installed(context: Context): Long =
        PackageInfoCompat.getLongVersionCode(context.packageManager.getPackageInfo(context.packageName, 0))

    /** Once per process: whatever an earlier run downloaded is of no more use. */
    fun cleanUp(context: Context) {
        if (cleaned) return
        cleaned = true
        folder(context).listFiles()?.forEach { it.delete() }
    }

    /** By itself the check is silent and at most every 6 hours; [manual] always asks and says what it found. */
    fun check(context: Context, api: Api, manual: Boolean = false) {
        if (checking || !manual && !checkDue(checkedAt, SystemClock.elapsedRealtime())) return
        val app = context.applicationContext
        checking = true
        answer = null
        scope.launch {
            val result = api.appInfo()
            checking = false
            if (result !is ApiResult.Ok) {
                if (manual) answer = "Couldn't check for updates. Try again."
                return@launch
            }
            checkedAt = SystemClock.elapsedRealtime()
            if (phase == Phase.DOWNLOADING) return@launch
            val info = result.value.takeIf { updateAvailable(installed(app), it) }
            if (info != release) {
                release = info
                phase = Phase.OFFERED
            }
            if (info == null && manual) answer = "You have the latest version"
        }
    }

    fun download(context: Context, api: Api) {
        if (phase == Phase.DOWNLOADING) return
        val app = context.applicationContext
        val before = job
        phase = Phase.DOWNLOADING
        progress = 0f
        job = scope.launch {
            before?.join() // a cancelled download deletes its file first
            // Asked again: a release published since the check has another size.
            val info = (api.appInfo() as? ApiResult.Ok)?.value
            if (info == null) {
                phase = Phase.FAILED
            } else if (!updateAvailable(installed(app), info)) {
                release = null
                phase = Phase.OFFERED
            } else {
                release = info
                val size = info.size!!
                if (api.downloadApk(apk(app), size) { progress = it.toFloat() / size }) {
                    phase = Phase.READY
                    installNow = true
                } else {
                    phase = Phase.FAILED
                }
            }
        }
    }

    fun cancel() {
        job?.cancel()
        phase = Phase.OFFERED
    }

    /** Log out. */
    fun reset() {
        cancel()
        release = null
        answer = null
        checkedAt = null
        installNow = false
        askPermission = false
    }

    /** Hands our own download to the system installer, which checks the signature and version and asks the user. */
    fun install(context: Context) {
        val file = apk(context)
        if (phase != Phase.READY) return
        if (file.length() != release?.size) { // the system may empty the cache
            phase = Phase.FAILED
            return
        }
        if (!context.packageManager.canRequestPackageInstalls()) {
            askPermission = true
            return
        }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
        context.startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }
}

/** The parts that must work on every screen: the check, the installer and the permission it needs. */
@Composable
fun UpdateEffects(api: Api) {
    val context = LocalContext.current
    LifecycleStartEffect(Unit) {
        Updater.check(context, api)
        onStopOrDispose {}
    }
    LifecycleResumeEffect(Updater.installNow) {
        if (Updater.installNow) {
            Updater.installNow = false
            Updater.install(context)
        }
        onPauseOrDispose {}
    }
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        if (context.packageManager.canRequestPackageInstalls()) Updater.install(context)
    }
    if (Updater.askPermission) {
        AlertDialog(
            onDismissRequest = { Updater.askPermission = false },
            title = { Text("Allow the update") },
            text = { Text("On the next screen, turn on \"Allow from this source\", then come back.") },
            confirmButton = {
                TextButton(onClick = {
                    Updater.askPermission = false
                    settings.launch(
                        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}")),
                    )
                }) { Text("Open settings") }
            },
            dismissButton = { TextButton(onClick = { Updater.askPermission = false }) { Text("Not now") } },
        )
    }
}

/** Shown while [Updater.release] is not null. */
@Composable
fun UpdateCard(api: Api) {
    val context = LocalContext.current
    val info = Updater.release ?: return
    val wide = Modifier.fillMaxWidth().heightIn(min = 48.dp)
    Card(
        Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
        ),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                "Update available · version ${info.versionName ?: info.versionCode}",
                style = MaterialTheme.typography.titleSmall,
            )
            when (Updater.phase) {
                Phase.OFFERED -> Button(onClick = { Updater.download(context, api) }, modifier = wide) { Text("Update") }
                Phase.DOWNLOADING -> {
                    Text("Downloading ${(Updater.progress * 100).toInt()} %")
                    LinearProgressIndicator(
                        progress = { Updater.progress }, modifier = Modifier.fillMaxWidth().height(8.dp),
                        trackColor = MaterialTheme.colorScheme.surface, gapSize = 0.dp, drawStopIndicator = {},
                    )
                    TextButton(onClick = Updater::cancel, modifier = wide) { Text("Cancel") }
                }
                Phase.FAILED -> {
                    Text("Download failed. Try again.")
                    Button(onClick = { Updater.download(context, api) }, modifier = wide) { Text("Retry") }
                }
                Phase.READY -> Button(onClick = { Updater.install(context) }, modifier = wide) { Text("Install") }
            }
        }
    }
}
