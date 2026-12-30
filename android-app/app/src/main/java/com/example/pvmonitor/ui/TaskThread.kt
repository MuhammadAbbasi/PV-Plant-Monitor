package com.example.pvmonitor.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.util.LruCache
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.core.content.FileProvider
import com.example.pvmonitor.data.Api
import com.example.pvmonitor.data.ApiResult
import com.example.pvmonitor.data.PlannedAction
import com.example.pvmonitor.data.PlannedActions
import com.example.pvmonitor.logic.clock
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File

private const val MAX_SIDE = 1600           // pixels: enough to read a label, about 300 kB as JPEG
private val photos = LruCache<String, Bitmap>(24)

/** The picture as an upright JPEG no larger than [MAX_SIDE]; null when it cannot be read. */
internal fun shrink(context: Context, uri: Uri): ByteArray? {
    return try {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_SIDE) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val bitmap = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) } ?: return null
        val turn = resolver.openInputStream(uri)?.use {
            when (ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        } ?: 0f
        val scale = minOf(1f, MAX_SIDE / maxOf(bitmap.width, bitmap.height).toFloat())
        val matrix = Matrix().apply { postScale(scale, scale); postRotate(turn) }
        val upright = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        ByteArrayOutputStream().also { upright.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
    } catch (e: Exception) { // unreadable file, a picture too large for memory
        null
    }
}

private const val MAX_PICK = 10

/** Comments and photos of one piece of work, oldest first, and the row to add one. [act] sends and reloads. */
@Composable
internal fun TaskThread(work: PlannedAction, api: Api, act: (suspend () -> ApiResult<PlannedActions>) -> Unit) {
    val context = LocalContext.current
    var text by rememberSaveable(work.id) { mutableStateOf("") }
    var menu by remember { mutableStateOf(false) }
    var full by remember { mutableStateOf<Bitmap?>(null) }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant

    fun send(uri: Uri) = act {
        val jpeg = withContext(Dispatchers.IO) { shrink(context, uri) }
        if (jpeg == null) ApiResult.Failed("The photo could not be read")
        else api.addPhoto(work.id, jpeg, text.trim()).also { if (it is ApiResult.Ok) text = "" }
    }
    val shot = remember {
        val file = File(context.cacheDir, "photos").apply { mkdirs() }.resolve("shot.jpg")
        FileProvider.getUriForFile(context, "${context.packageName}.files", file)
    }
    val take = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { taken -> if (taken) send(shot) }
    // Several at once: sent one after the other, the caption on the first.
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(MAX_PICK)) { uris ->
        if (uris.isNotEmpty()) act {
            var result: ApiResult<PlannedActions> = ApiResult.Failed("The photo could not be read")
            for (uri in uris) {
                val jpeg = withContext(Dispatchers.IO) { shrink(context, uri) } ?: continue
                result = api.addPhoto(work.id, jpeg, text.trim())
                if (result !is ApiResult.Ok) break
                text = ""
            }
            result
        }
    }

    Column {
        for (c in work.comments) Column(Modifier.padding(top = 8.dp)) {
            Text("${c.name} · ${clock(c.at).orEmpty()}", style = MaterialTheme.typography.labelMedium, color = quiet)
            if (c.text.isNotBlank()) Text(c.text)
            c.photo?.let { name -> Photo(api, work.id, name) { full = it } }
        }
        Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(text, { text = it.take(1000) }, Modifier.weight(1f), placeholder = { Text("Comment") }, maxLines = 4)
            Box {
                TextButton(onClick = { menu = true }) { Text("Photo") }
                DropdownMenu(menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Take a photo") }, onClick = { menu = false; take.launch(shot) })
                    DropdownMenuItem(text = { Text("Choose photos") }, onClick = {
                        menu = false
                        pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    })
                }
            }
            TextButton(
                onClick = { val words = text.trim(); act { api.commentAction(work.id, words).also { if (it is ApiResult.Ok) text = "" } } },
                enabled = text.isNotBlank(),
            ) { Text("Send") }
        }
    }
    full?.let { picture ->
        Dialog(onDismissRequest = { full = null }) {
            Image(picture.asImageBitmap(), "Photo", Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { full = null })
        }
    }
}

@Composable
private fun Photo(api: Api, action: String, name: String, onOpen: (Bitmap) -> Unit) {
    var bitmap by remember(name) { mutableStateOf(photos.get(name)) }
    LaunchedEffect(name) {
        if (bitmap == null) bitmap = api.photo(action, name)
            ?.let { withContext(Dispatchers.Default) { BitmapFactory.decodeByteArray(it, 0, it.size) } }
            ?.also { photos.put(name, it) }
    }
    val shown = bitmap
    if (shown == null) {
        Text("Photo", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    } else {
        Image(shown.asImageBitmap(), "Photo, tap to enlarge",
            Modifier.padding(top = 4.dp).heightIn(max = 180.dp).clip(RoundedCornerShape(8.dp)).clickable { onOpen(shown) })
    }
}
