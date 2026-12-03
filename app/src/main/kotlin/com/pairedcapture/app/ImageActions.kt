package com.pairedcapture.app

import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun ImageActions(image: SavedImage, label: String, report: (String, Exception) -> Unit) {
    val context = LocalContext.current
    val file = image.file
    val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase(Locale.ROOT))
        ?: "application/octet-stream"
    val filename = "${file.parentFile?.name}-${file.name}"
    val scope = rememberCoroutineScope()
    var saving by remember(file) { mutableStateOf(false) }
    fun notify(message: String) = Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    fun save(destination: Uri?) {
        if (saving) return
        saving = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (destination != null) copyOriginal(context, file, destination)
                    else if (Build.VERSION.SDK_INT >= 29) download(context, file, filename, mime)
                }
                notify(if (destination == null) "$label saved to Downloads" else "$label saved")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                report("Download $label (${image.format.encoding})", e)
                notify("Could not download $label: ${e.localizedMessage}")
            } finally {
                saving = false
            }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(mime)) { uri ->
        if (uri != null) save(uri)
    }
    Column {
        OutlinedButton(onClick = {
            try {
                check(file.isFile && file.canRead() && file.length() > 0) { "Saved original is missing, empty or unreadable" }
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.capturefiles", file)
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = mime
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newUri(context.contentResolver, label, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(send, "Share $label"))
            } catch (e: Exception) {
                report("Share $label (${image.format.encoding})", e)
                notify("Could not share $label: ${e.localizedMessage}")
            }
        }, modifier = Modifier.fillMaxWidth()) { Text("Share") }
        OutlinedButton(onClick = {
            if (Build.VERSION.SDK_INT >= 29) save(null) else try { picker.launch(filename) } catch (e: Exception) {
                report("Open download destination for $label", e)
                notify("Download destination unavailable · See Diagnostics")
            }
        }, enabled = !saving, modifier = Modifier.fillMaxWidth()) { Text(if (saving) "Saving…" else "Download") }
    }
}

private fun copyOriginal(context: Context, file: File, uri: Uri) {
    file.inputStream().use { input ->
        val output = context.contentResolver.openOutputStream(uri, "w") ?: throw IOException("Cannot open destination")
        output.use { input.copyTo(it) }
    }
}

@RequiresApi(29)
private fun download(context: Context, file: File, filename: String, mime: String) {
    val resolver = context.contentResolver
    val values = ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
        put(MediaStore.MediaColumns.MIME_TYPE, mime)
        put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        put(MediaStore.MediaColumns.IS_PENDING, 1)
    }
    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        ?: throw IOException("Cannot create download")
    try {
        copyOriginal(context, file, uri)
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        if (resolver.update(uri, values, null, null) != 1) throw IOException("Cannot publish download")
    } catch (e: Exception) {
        runCatching { resolver.delete(uri, null, null) }
        throw e
    }
}
