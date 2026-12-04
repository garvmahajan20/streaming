package com.pairedcapture.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.streaming.capture.api.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    private val captureModel: CaptureViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        captureModel.onUsbAttachIntent(intent?.action, intent?.usbDevice())
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = palette) { CaptureApp(captureModel) }
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        captureModel.onUsbAttachIntent(intent.action, intent.usbDevice())
    }
}

@Suppress("DEPRECATION")
private fun android.content.Intent.usbDevice(): UsbDevice? =
    getParcelableExtra(UsbManager.EXTRA_DEVICE) as? UsbDevice

private val palette = darkColorScheme(
    primary = Color(0xFF80E2D1), onPrimary = Color(0xFF00382F),
    background = Color(0xFF0D141A), surface = Color(0xFF151F28),
    surfaceVariant = Color(0xFF243340), onSurface = Color(0xFFEEF5F9),
    onSurfaceVariant = Color(0xFFB7C7D3),
    tertiary = Color(0xFFFFB98D), outline = Color(0xFF435566)
)

private enum class Page(val label: String) { CAPTURE("Capture"), MEDIA("Media"), DIAGNOSTICS("Diagnostics") }

@Composable
private fun CaptureApp(model: CaptureViewModel) {
    val ui by model.ui.collectAsStateWithLifecycle()
    var page by rememberSaveable { mutableStateOf(Page.CAPTURE) }
    var selected by rememberSaveable { mutableStateOf<String?>(null) }
    var anonymousSession by rememberSaveable { mutableStateOf("") }
    var hand by rememberSaveable { mutableStateOf<String?>(null) }
    var pose by rememberSaveable { mutableStateOf<Boolean?>(null) }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    LaunchedEffect(model) { model.messages.collect { snackbar.showSnackbar(it) } }
    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        model.cameraPermissionGranted(it)
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    LaunchedEffect(Unit) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            cameraPermission.launch(Manifest.permission.CAMERA)
        } else model.cameraPermissionGranted(true)
    }
    var reportToWrite by rememberSaveable { mutableStateOf<String?>(null) }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val body = reportToWrite
        reportToWrite = null
        if (uri != null && body != null) {
            scope.launch {
                val status = try {
                    withContext(Dispatchers.IO) {
                        val stream = checkNotNull(context.contentResolver.openOutputStream(uri, "wt"))
                        stream.use { it.write(body.encodeToByteArray()) }
                    }
                    "Diagnostic report exported"
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    model.reportFileError("Write diagnostic export", null, e)
                    "Report could not be exported. ${e.message ?: "Choose another destination."}"
                }
                snackbar.showSnackbar(status)
            }
        }
    }

    DisposableEffect(page, lifecycle) {
        val observer = LifecycleEventObserver { _, _ ->
            model.setPreviewScreen(page == Page.CAPTURE && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        }
        lifecycle.addObserver(observer)
        model.setPreviewScreen(page == Page.CAPTURE && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
        onDispose {
            lifecycle.removeObserver(observer)
            model.setPreviewScreen(false)
        }
    }

    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> model.appForegrounded(true)
                Lifecycle.Event.ON_PAUSE -> model.appForegrounded(false)
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) model.appForegrounded(true)
        onDispose { lifecycle.removeObserver(observer) }
    }

    BackHandler(page == Page.MEDIA && selected != null) { selected = null }

    if (page == Page.CAPTURE) {
        CaptureScreen(ui, model, anonymousSession, { anonymousSession = it.take(64) },
            hand, { hand = it }, pose, { pose = it }, { page = Page.MEDIA }, { page = Page.DIAGNOSTICS })
        return
    }
    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            Surface(color = palette.surface, tonalElevation = 3.dp) {
                Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Page.entries.forEach { tab ->
                        TextButton(
                            onClick = { page = tab },
                            modifier = Modifier.weight(1f).padding(vertical = 4.dp),
                            colors = ButtonDefaults.textButtonColors(
                                contentColor = if (page == tab) palette.primary else palette.onSurfaceVariant
                            )
                        ) { Text(tab.label, fontWeight = if (page == tab) FontWeight.Bold else FontWeight.Medium) }
                    }
                }
            }
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            Row(
                Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, top = 17.dp, bottom = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("E8 Paired Capture", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Text(ui.mode.label(), color = palette.primary, style = MaterialTheme.typography.labelLarge)
            }
            HorizontalDivider(color = palette.outline)
            when (page) {
                Page.CAPTURE -> Unit
                Page.MEDIA -> {
                    val entry = ui.entries.firstOrNull { it.id == selected }
                    if (entry != null) MediaDetail(entry, model, onBack = { selected = null })
                    else MediaList(ui.entries, clearMedia = model::clearMedia) { selected = it.id }
                }
                Page.DIAGNOSTICS -> DiagnosticsScreen(ui.report, ui.capturing, ui.changing,
                    ui.mode == SourceMode.USB, model::runHardwarePreflight, model::recordE8BatteryObservation,
                    copy = {
                        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        manager.setPrimaryClip(ClipData.newPlainText("E8 diagnostics", ui.report.summary()))
                        scope.launch { snackbar.showSnackbar("Diagnostic summary copied") }
                    },
                    export = {
                        try {
                            reportToWrite = ui.report.json()
                            export.launch("e8-diagnostics-${ui.report.state.mode.name.lowercase()}-${ui.report.id}.json")
                        } catch (e: Exception) {
                            reportToWrite = null
                            model.reportFileError("Open diagnostic export destination", null, e)
                            scope.launch { snackbar.showSnackbar("Export unavailable. Use Copy summary.") }
                        }
                    })
            }
        }
    }
}

@Composable
private fun CaptureScreen(
    ui: CaptureUi,
    model: CaptureViewModel,
    anonymousSession: String,
    updateSession: (String) -> Unit,
    hand: String?,
    updateHand: (String?) -> Unit,
    pose: Boolean?,
    updatePose: (Boolean?) -> Unit,
    openMedia: () -> Unit,
    openDiagnostics: () -> Unit
) {
    var showFaults by rememberSaveable { mutableStateOf(false) }
    var showStudy by rememberSaveable { mutableStateOf(false) }
    val fixtureLabel = when (ui.mode) {
        SourceMode.SIMULATED -> "Simulated"
        SourceMode.REPLAY -> "Synthetic replay"
        SourceMode.USB -> "E8"
    }

    var options by rememberSaveable { mutableStateOf(false) }
    BoxWithConstraints(Modifier.fillMaxSize().background(Color.Black)) {
        val pane: @Composable (Modifier, Feed, Picture?, Boolean) -> Unit = { modifier, feed, picture, stale ->
            val sourceLabel = if (ui.mode == SourceMode.USB && feed == Feed.VISIBLE) "Android phone rear RGB" else "$fixtureLabel ${feed.label()}"
            val phoneRgb = ui.mode == SourceMode.USB && feed == Feed.VISIBLE
            PreviewPane(modifier, sourceLabel, picture, stale, if (phoneRgb) model::focusPhone else null) {
                model.displayed(feed, it.frame.session, it.frame.sequence)
            }
        }
        if (maxHeight >= maxWidth) {
            Column(Modifier.fillMaxSize()) {
                pane(Modifier.fillMaxWidth().weight(1f), Feed.THERMAL, ui.thermal, ui.thermalStale)
                pane(Modifier.fillMaxWidth().weight(1f), Feed.VISIBLE, ui.visible, ui.visibleStale)
            }
        } else {
            Row(Modifier.fillMaxSize()) {
                pane(Modifier.fillMaxHeight().weight(1f), Feed.THERMAL, ui.thermal, ui.thermalStale)
                pane(Modifier.fillMaxHeight().weight(1f), Feed.VISIBLE, ui.visible, ui.visibleStale)
            }
        }
        Column(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(8.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            ui.notice?.let { TextButton(onClick = openDiagnostics,
                colors = ButtonDefaults.textButtonColors(containerColor = Color.Black.copy(alpha = .8f))) {
                Text(it.observation, color = Color.White)
            } }
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                FilledTonalButton(onClick = openMedia) { Text("Media") }
                Button(onClick = { model.capture(StudyMetadata(anonymousSession.trim(), hand, pose)) },
                    enabled = ui.enabled,
                    modifier = Modifier.size(72.dp).semantics { contentDescription = "Capture photo" },
                    shape = androidx.compose.foundation.shape.CircleShape,
                    contentPadding = PaddingValues(6.dp)) {
                    Box(Modifier.fillMaxSize().background(Color.White.copy(alpha = if (ui.enabled) 1f else .35f),
                        androidx.compose.foundation.shape.CircleShape))
                }
                FilledTonalButton(onClick = { options = true }) { Text("Options") }
            }
        }
    }
    if (!options) return
    androidx.compose.ui.window.Dialog(onDismissRequest = { options = false }) {
        Surface(shape = RoundedCornerShape(16.dp)) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { options = false }) { Text("Done") }
                    TextButton(onClick = { options = false; openDiagnostics() }) { Text("Diagnostics") }
                }
                if (BuildConfig.DEBUG) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        SourceMode.entries.forEach { mode ->
                            FilterChip(
                                selected = ui.mode == mode, enabled = !ui.changing && !ui.capturing,
                                onClick = { model.changeMode(mode) },
                                label = { Text(
                                    when (mode) {
                                        SourceMode.SIMULATED -> "Simulated"
                                        SourceMode.REPLAY -> "Replay"
                                        SourceMode.USB -> "E8 USB"
                                    }
                                ) }
                            )
                        }
                    }
                }
                if (ui.mode != SourceMode.USB) {
                    Text("Rendered thermal fixture · Synthetic timestamps", color = palette.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall)
                }
                if (ui.mode == SourceMode.USB && ui.thermalRenderedOnly) {
                    Text(Code.THERMAL_RENDERED_ONLY.notice(Feed.THERMAL).observation, color = palette.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall)
                }
                ui.notice?.let {
                    Surface(color = palette.surfaceVariant, shape = RoundedCornerShape(12.dp)) {
                        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(it.observation, fontWeight = FontWeight.SemiBold)
                            ui.details?.let { details -> Text(details, style = MaterialTheme.typography.bodySmall) }
                            it.action?.let { action -> Text(action, color = palette.onSurfaceVariant, style = MaterialTheme.typography.bodySmall) }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = model::retry, enabled = !ui.changing && !ui.capturing,
                        modifier = Modifier.heightIn(min = 52.dp)) {
                        Text(if (ui.report.events.lastOrNull { it.code != "STAGE_REACHED" }?.code == Code.USB_NO_DEVICE.name) "Scan again" else "Retry")
                    }
                }
                TextButton(onClick = { showStudy = !showStudy }) { Text(if (showStudy) "Hide research metadata" else "Research metadata") }
                if (showStudy) {
                    OutlinedTextField(anonymousSession, updateSession, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text("Anonymous research session") })
                    Text("Hand side")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("Left", "Right").forEach { choice ->
                            FilterChip(selected = hand == choice, onClick = { updateHand(if (hand == choice) null else choice) },
                                label = { Text(choice) })
                        }
                    }
                    Text("Closed-fist pose")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(selected = pose == true, onClick = { updatePose(if (pose == true) null else true) },
                            label = { Text("Yes") })
                        FilterChip(selected = pose == false, onClick = { updatePose(if (pose == false) null else false) },
                            label = { Text("No") })
                    }
                }
                if (BuildConfig.DEBUG && ui.mode != SourceMode.USB) {
                    TextButton(onClick = { showFaults = !showFaults }) { Text(if (showFaults) "Hide debug controls" else "Debug controls") }
                    if (showFaults) FaultPanel(ui.faults, model::setFaults)
                }
            }
        }
    }
}

@Composable
private fun PreviewPane(modifier: Modifier, title: String, picture: Picture?, stale: Boolean,
    focus: (suspend (PreviewFrame, Float, Float) -> String)?, onDisplay: (Picture) -> Unit) {
    Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
            if (picture == null) {
                Text("Waiting for frame", style = MaterialTheme.typography.bodySmall, color = palette.onSurfaceVariant)
            } else {
                val bitmap = remember(picture) { picture.bitmap.oriented(picture.frame.format.orientationDegrees).asImageBitmap() }
                val reportDisplay = remember(picture) {
                    var counted = false
                    val onDraw: () -> Unit = {
                        if (!counted) {
                            counted = true
                            onDisplay(picture)
                        }
                    }
                    onDraw
                }
                Image(bitmap, title, Modifier.fillMaxSize().drawWithContent {
                    drawContent()
                    reportDisplay()
                }, contentScale = ContentScale.Crop)
                if (focus != null && !stale) {
                    key(picture.frame.session, picture.frame.sourceGeneration, picture.frame.format) {
                        PhoneFocusOverlay(picture.frame, bitmap.width, bitmap.height, focus)
                    }
                }
                if (stale) {
                    Surface(Modifier.align(Alignment.BottomStart).padding(6.dp),
                        color = palette.surfaceVariant, shape = RoundedCornerShape(6.dp)) {
                        Text("Last frame", Modifier.padding(horizontal = 8.dp, vertical = 4.dp), color = palette.tertiary,
                            style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        Text(title, Modifier.align(Alignment.TopStart).statusBarsPadding().padding(8.dp)
            .background(Color.Black.copy(alpha = .72f), RoundedCornerShape(6.dp)).padding(6.dp),
            color = Color.White, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun FaultPanel(faults: SimulationFaults, apply: (SimulationFaults) -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        FaultSwitch("Freeze thermal feed", faults.freezeThermal) { apply(faults.copy(freezeThermal = it)) }
        FaultSwitch("Freeze visible feed", faults.freezeVisible) { apply(faults.copy(freezeVisible = it)) }
        FaultSwitch("Delay visible delivery", faults.delayVisible) { apply(faults.copy(delayVisible = it)) }
        FaultSwitch("Exceed pair-time limit", faults.separateTiming) { apply(faults.copy(separateTiming = it)) }
        FaultSwitch("Malformed visible frames", faults.malformedVisible) { apply(faults.copy(malformedVisible = it)) }
        FaultSwitch("Disconnect during capture", faults.disconnectCapture) { apply(faults.copy(disconnectCapture = it)) }
        FaultSwitch("Deny permission on retry", faults.denyPermission) { apply(faults.copy(denyPermission = it)) }
        FaultSwitch("Fail the second write", faults.failSecondWrite) { apply(faults.copy(failSecondWrite = it)) }
    }
}

@Composable
private fun FaultSwitch(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked, onChange, Modifier.semantics { contentDescription = label })
    }
}

@Composable
private fun MediaList(entries: List<MediaEntry>, clearMedia: () -> Unit, open: (MediaEntry) -> Unit) {
    var confirmClear by remember { mutableStateOf(false) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Text("Media", style = MaterialTheme.typography.headlineSmall)
                OutlinedButton(onClick = { confirmClear = true }, enabled = entries.isNotEmpty()) { Text("Clear Media") }
            }
        }
        if (entries.isEmpty()) item { Text("Capture a pair to see it here.", color = palette.onSurfaceVariant) }
        items(entries, key = { it.id }) { entry ->
            Card(onClick = { open(entry) }, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("${entry.mode.label()} pair", fontWeight = FontWeight.Bold)
                    Text(formatDate(entry.date), style = MaterialTheme.typography.bodyMedium)
                    Text(entry.id, color = palette.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
    if (confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        title = { Text("Clear all Media?") },
        text = { Text("This permanently deletes all saved capture pairs from this app.") },
        confirmButton = { TextButton(onClick = { confirmClear = false; clearMedia() }) { Text("Delete all") } },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } }
    )
}

@Composable
private fun MediaDetail(entry: MediaEntry, model: CaptureViewModel, onBack: () -> Unit) {
    var confirmDelete by remember(entry.id) { mutableStateOf(false) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        TextButton(onClick = onBack) { Text("Back to Media") }
        Text("${entry.mode.label()} pair", style = MaterialTheme.typography.headlineSmall)
        Text(formatDate(entry.date), color = palette.onSurfaceVariant)
        Text(entry.id, style = MaterialTheme.typography.bodySmall, color = palette.onSurfaceVariant)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            StoredPane(Modifier.weight(1f), "Thermal", entry.thermal) { operation, error ->
                model.reportFileError(operation, Feed.THERMAL, error)
            }
            StoredPane(Modifier.weight(1f), "Visible RGB", entry.visible) { operation, error ->
                model.reportFileError(operation, Feed.VISIBLE, error)
            }
        }
        OutlinedButton(onClick = { confirmDelete = true }, modifier = Modifier.fillMaxWidth()) { Text("Delete capture") }
    }
    if (confirmDelete) AlertDialog(
        onDismissRequest = { confirmDelete = false },
        title = { Text("Delete this capture?") },
        text = { Text("Both the thermal and RGB originals will be removed.") },
        confirmButton = { TextButton(onClick = { confirmDelete = false; model.deleteCapture(entry.id) }) { Text("Delete") } },
        dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } }
    )
}

@Composable
private fun StoredPane(modifier: Modifier, name: String, image: SavedImage, report: (String, Exception) -> Unit) {
    var finished by remember(image) { mutableStateOf(false) }
    var bitmap by remember(image) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(image) {
        try {
            bitmap = withContext(Dispatchers.IO) {
                val decoded = if (image.format.encoding.equals("NV21", ignoreCase = true)) {
                    val pixels = Nv21PreviewConverter.toArgb(image.file.readBytes(), image.format.width, image.format.height)
                    Bitmap.createBitmap(pixels, image.format.width, image.format.height, Bitmap.Config.ARGB_8888)
                } else {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(image.file.path, bounds)
                    var sample = 1
                    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1600) sample *= 2
                    BitmapFactory.decodeFile(image.file.path, BitmapFactory.Options().apply { inSampleSize = sample })
                }
                decoded?.oriented(image.format.orientationDegrees)
            } ?: error("Saved ${image.format.encoding} ${image.format.width}x${image.format.height} original could not be decoded (${image.file.length()} bytes)")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            report("Open $name in Media", e)
        }
        finished = true
    }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(name, fontWeight = FontWeight.Bold)
        Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(12.dp)).background(palette.surface),
            contentAlignment = Alignment.Center) {
            bitmap?.let {
                Image(it.asImageBitmap(), "$name original", Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            } ?: Text(if (finished) "Preview unavailable · See Diagnostics" else "Opening original",
                Modifier.padding(8.dp), style = MaterialTheme.typography.bodySmall)
        }
        ImageActions(image, name, report)
        val (displayWidth, displayHeight) = image.format.orientedDimensions()
        Text("${displayWidth} × ${displayHeight} · ${image.format.encoding}",
            style = MaterialTheme.typography.bodySmall)
        Text(image.mode, color = palette.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun DiagnosticsScreen(report: DiagnosticReport, preflightRunning: Boolean, changing: Boolean, usbMode: Boolean,
    runPreflight: () -> Unit, recordBattery: (E8BatteryLevelObserved, E8ChargingObserved) -> Unit,
    copy: () -> Unit, export: () -> Unit) {
    var showBatteryDialog by remember { mutableStateOf(false) }
    var batteryLevel by remember { mutableStateOf(E8BatteryLevelObserved.UNKNOWN) }
    var charging by remember { mutableStateOf(E8ChargingObserved.UNKNOWN) }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Text("Diagnostics", style = MaterialTheme.typography.headlineSmall)
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = copy) { Text("Copy summary") }
                    Button(onClick = export) { Text("Export report") }
                }
                OutlinedButton(onClick = runPreflight, enabled = !preflightRunning && !changing, modifier = Modifier.fillMaxWidth()) {
                    Text(if (preflightRunning) "Preflight running…" else "Run hardware preflight")
                }
                Text("E8 battery level is not exposed to the app over USB. Check the camera’s own battery icon, then record what it shows.",
                    color = palette.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = { showBatteryDialog = true }, enabled = usbMode && !changing,
                    modifier = Modifier.fillMaxWidth()) { Text("Record E8 battery / charging state") }
            }
        }
        if (report.preflightChecks.isNotEmpty()) {
            item { Text("Hardware preflight", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold) }
            items(report.preflightChecks) { check ->
                DiagnosticCard("${check.status} · ${check.name}",
                    "${check.at}\n${check.detail}" +
                        if (check.exceptionFrames.isEmpty()) "" else "\n${check.exceptionFrames.joinToString("\n")}")
            }
        }
        item { DiagnosticCard("Connection", report.identity) }
        item { DiagnosticCard("Thermal", report.thermal.summary()) }
        item { DiagnosticCard("Visible RGB", report.visible.summary()) }
        item { DiagnosticCard("Pairing", "Method: ${report.method ?: "unknown"}\n${report.pair}") }
        report.firstFailure?.let {
            item { DiagnosticCard("First failure", "${it.stage} · ${it.code}\n${it.detail()}") }
        }
        item { Text("Event timeline", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold) }
        if (report.events.isEmpty()) item { Text("No events recorded.", color = palette.onSurfaceVariant) }
        items(report.events) { item ->
            DiagnosticCard("${item.stage} · ${item.code}",
                "${item.at}\n${item.source?.label() ?: "Source unknown"} · ${item.session ?: "Session unknown"}\n" +
                    "${item.elapsedNanos.millis()} · ${item.detail()}")
        }
    }
    if (showBatteryDialog) AlertDialog(
        onDismissRequest = { showBatteryDialog = false },
        title = { Text("Observed on E8 display") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("Battery level")
                E8BatteryLevelObserved.entries.forEach { option ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = batteryLevel == option, onClick = { batteryLevel = option })
                        Text(when (option) {
                            E8BatteryLevelObserved.LOW -> "Low"
                            E8BatteryLevelObserved.NORMAL -> "Normal"
                            E8BatteryLevelObserved.UNKNOWN -> "Not sure"
                        })
                    }
                }
                Text("Charging indication")
                E8ChargingObserved.entries.forEach { option ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = charging == option, onClick = { charging = option })
                        Text(when (option) {
                            E8ChargingObserved.CHARGING_FROM_PHONE -> "Charging from phone"
                            E8ChargingObserved.NOT_CHARGING -> "Not charging"
                            E8ChargingObserved.UNKNOWN -> "Not sure"
                        })
                    }
                }
                Text("This records your observation with USB permission and UVC frame status; it does not read or infer battery telemetry.",
                    color = palette.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { TextButton(onClick = {
            recordBattery(batteryLevel, charging)
            showBatteryDialog = false
        }) { Text("Record") } },
        dismissButton = { TextButton(onClick = { showBatteryDialog = false }) { Text("Cancel") } }
    )
}

@Composable
private fun DiagnosticCard(title: String, text: String) {
    Surface(shape = RoundedCornerShape(12.dp), color = palette.surface) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(title, fontWeight = FontWeight.Bold)
            Text(text, color = palette.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
}

private fun formatDate(date: String): String = runCatching {
    DateTimeFormatter.ofPattern("dd MMM yyyy · HH:mm:ss").withZone(ZoneId.systemDefault()).format(Instant.parse(date))
}.getOrDefault(date)
