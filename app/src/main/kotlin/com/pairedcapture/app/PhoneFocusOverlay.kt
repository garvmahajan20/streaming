package com.pairedcapture.app

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.streaming.capture.api.PreviewFrame
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun PhoneFocusOverlay(frame: PreviewFrame, width: Int, height: Int,
    focus: suspend (PreviewFrame, Float, Float) -> String) {
    val currentFrame by rememberUpdatedState(frame)
    val currentFocus by rememberUpdatedState(focus)
    val scope = rememberCoroutineScope()
    var job by remember { mutableStateOf<Job?>(null) }
    var marker by remember { mutableStateOf<Offset?>(null) }
    var status by remember { mutableStateOf("Tap to focus") }
    Box(Modifier.fillMaxSize().pointerInput(width, height) {
        detectTapGestures { tap ->
            val tappedFrame = currentFrame
            // Undo the centered ContentScale.Crop, then undo the preview bitmap rotation.
            val scale = maxOf(size.width.toFloat() / width, size.height.toFloat() / height)
            val u = ((tap.x - (size.width - width * scale) / 2) / (width * scale)).coerceIn(0f, 1f)
            val v = ((tap.y - (size.height - height * scale) / 2) / (height * scale)).coerceIn(0f, 1f)
            val point = when (tappedFrame.format.orientationDegrees) {
                90 -> Offset(v, 1f - u)
                180 -> Offset(1f - u, 1f - v)
                270 -> Offset(1f - v, u)
                else -> Offset(u, v)
            }
            job?.cancel()
            marker = tap
            status = "Focusing…"
            job = scope.launch {
                status = currentFocus(tappedFrame, point.x, point.y)
                delay(2500)
                marker = null
                status = "Tap to focus"
            }
        }
    }) {
        Canvas(Modifier.fillMaxSize()) {
            marker?.let { drawCircle(Color.White, 22.dp.toPx(), it, style = Stroke(2.dp.toPx())) }
        }
        Text(status, Modifier.align(Alignment.TopEnd).statusBarsPadding().padding(8.dp),
            color = Color.White, style = androidx.compose.material3.MaterialTheme.typography.labelMedium)
    }
}
