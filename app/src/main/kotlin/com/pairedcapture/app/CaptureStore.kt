package com.pairedcapture.app

import com.streaming.capture.api.*
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal data class StudyMetadata(val anonymousSession: String, val handSide: String?, val closedFist: Boolean?)
internal data class SavedImage(
    val file: File,
    val format: ImageFormat,
    val mode: String,
    val sourceIdentity: PhysicalSourceId = PhysicalSourceId.UNKNOWN,
    val acquisitionType: AcquisitionType = AcquisitionType.IMPORTED_ORIGINAL,
    val sourceGeneration: Long = 0L,
    val sourceSessionId: String? = null
)
internal data class MediaEntry(
    val id: String,
    val date: String,
    val mode: SourceMode,
    val thermal: SavedImage,
    val visible: SavedImage
)

internal class CaptureStore(private val root: File) {
    fun preflightWritable() {
        check(root.isDirectory || root.mkdirs()) { "Capture directory is not writable" }
        val probe = File(root, ".preflight-${UUID.randomUUID()}")
        try {
            FileOutputStream(probe).use { stream ->
                stream.write(byteArrayOf(0x45, 0x38, 0x50, 0x46))
                stream.fd.sync()
            }
            check(probe.length() == 4L) { "Capture directory write verification failed" }
        } finally {
            probe.delete()
        }
    }

    fun recoverAndList(): List<MediaEntry> {
        root.mkdirs()
        root.listFiles()?.filter { it.name.startsWith(".pending-") || it.name.startsWith(".deleting-") }
            ?.forEach { it.deleteRecursively() }
        return list()
    }

    fun list(): List<MediaEntry> = root.listFiles().orEmpty()
        .filter { it.isDirectory && !it.name.startsWith(".") }
        .mapNotNull { directory -> runCatching { read(directory) }.getOrNull() }
        .sortedByDescending { it.date }

    /** Removes only a committed UUID capture directory; staged transactions are never addressable. */
    fun deleteCapture(id: String) {
        val uuid = runCatching { UUID.fromString(id) }.getOrNull()
        require(uuid != null && uuid.toString().equals(id, ignoreCase = true)) { "Invalid capture ID" }
        val target = File(root, uuid.toString())
        if (target.exists()) {
            check(target.isDirectory) { "Capture is not a directory" }
            deleteCommittedDirectory(target)
        }
    }

    /** Clears committed captures only. Pending staged pairs remain owned by their active transaction. */
    fun clearMedia() {
        root.listFiles().orEmpty().filter { it.isDirectory && !it.name.startsWith(".") }.forEach { directory ->
            val uuid = runCatching { UUID.fromString(directory.name) }.getOrNull()
            if (uuid != null && uuid.toString() == directory.name) {
                deleteCommittedDirectory(directory)
            }
        }
    }

    private fun deleteCommittedDirectory(directory: File) {
        val tombstone = File(root, ".deleting-${directory.name}-${UUID.randomUUID()}")
        Files.move(directory.toPath(), tombstone.toPath(), ATOMIC_MOVE)
        check(tombstone.deleteRecursively()) { "Could not remove capture ${directory.name}" }
    }

    suspend fun save(
        pair: CapturePair,
        mode: SourceMode,
        study: StudyMetadata,
        failSecondWrite: Boolean,
        requireCurrentSession: () -> Unit
    ): MediaEntry {
        val id = UUID.randomUUID().toString()
        val pending = File(root, ".pending-$id")
        val destination = File(root, id)
        var moved = false
        try {
            withContext(Dispatchers.IO) {
                val thermalName = safeName(pair.thermal.filename)
                val visibleName = safeName(pair.visible.filename)
                val containerName = pair.container?.let { safeName(it.filename) }
                val names = listOfNotNull(thermalName, visibleName, containerName, "manifest.json")
                require(names.map { it.lowercase(java.util.Locale.ROOT) }.distinct().size == names.size) {
                    "Original filenames must be unique within a capture"
                }
                write(pair, "staging directory") { check(pending.mkdirs()) }
                write(pair, "thermal original") { sync(File(pending, thermalName), pair.thermal.bytes.copy()) }
                write(pair, "visible original") {
                    if (failSecondWrite) error("Injected failure on second write")
                    sync(File(pending, visibleName), pair.visible.bytes.copy())
                }
                pair.container?.let { container ->
                    write(pair, "original camera container") {
                        sync(File(pending, checkNotNull(containerName)), container.bytes.copy())
                    }
                }
                val manifest = JSONObject().apply {
                    put("schemaVersion", 1)
                    put("id", id)
                    put("sourceMode", mode.name)
                    put("session", pair.session)
                    put("captureRequestId", pair.captureRequestId)
                    put("acquiredAt", pair.acquiredAt.toString())
                    put("pairMethod", pair.method.name)
                    put("differenceNanos", pair.differenceNanos ?: JSONObject.NULL)
                    put("thermal", pair.thermal.json(thermalName, pair.thermalAgeNanos))
                    put("visible", pair.visible.json(visibleName, pair.visibleAgeNanos))
                    put("cameraContainer", containerName ?: JSONObject.NULL)
                    put("fixtureOrigin", pair.fixtureOrigin ?: JSONObject.NULL)
                    put("appVersion", BuildConfig.VERSION_NAME)
                    put("androidArrivalIncludesTransportDelay", true)
                    put("hardwareSynchronizedExposure", false)
                    if (study.anonymousSession.isNotBlank()) put("anonymousResearchSession", study.anonymousSession)
                    study.handSide?.let { put("handSide", it) }
                    study.closedFist?.let { put("closedFist", it) }
                }
                write(pair, "manifest") { sync(File(pending, "manifest.json"), manifest.toString(2).encodeToByteArray()) }
            }
            // The caller serializes this boundary with UI connection changes.
            requireCurrentSession()
            write(pair, "commit") { Files.move(pending.toPath(), destination.toPath(), ATOMIC_MOVE); moved = true }
            val entry = read(destination)
            moved = false
            return entry
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: CaptureException) {
            throw e
        } catch (e: Exception) {
            throw failure(pair, "capture metadata", e)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { pending.deleteRecursively() }
            if (moved) withContext(NonCancellable + Dispatchers.IO) { destination.deleteRecursively() }
        }
    }

    private fun read(directory: File): MediaEntry {
        val manifest = JSONObject(File(directory, "manifest.json").readText())
        check(manifest.getString("id") == directory.name)
        fun image(key: String): SavedImage {
            val obj = manifest.getJSONObject(key)
            val file = File(directory, safeName(obj.getString("filename")))
            check(file.isFile && file.length() > 0)
            val identity = runCatching { PhysicalSourceId.valueOf(obj.optString("sourceIdentity")) }.getOrDefault(
                if (key == "visible") PhysicalSourceId.ANDROID_PHONE_REAR_CAMERA_RGB else PhysicalSourceId.FLIR_E8_THERMAL_UVC)
            val acquisition = runCatching { AcquisitionType.valueOf(obj.optString("acquisitionType")) }
                .getOrDefault(AcquisitionType.IMPORTED_ORIGINAL)
            val sourceSession = if (obj.has("sessionId") && !obj.isNull("sessionId")) obj.getString("sessionId") else null
            return SavedImage(file, ImageFormat(obj.getString("encoding"), obj.getInt("width"),
                obj.getInt("height"), obj.getInt("orientationDegrees")), obj.getString("cameraMode"), identity, acquisition,
                obj.optLong("sourceGeneration", 0L), sourceSession)
        }
        if (!manifest.isNull("cameraContainer")) {
            check(File(directory, safeName(manifest.getString("cameraContainer"))).isFile)
        }
        return MediaEntry(directory.name, manifest.getString("acquiredAt"),
            SourceMode.valueOf(manifest.getString("sourceMode")), image("thermal"), image("visible"))
    }

    private fun OriginalImage.json(name: String, age: Long?) = JSONObject().apply {
        put("filename", name)
        put("source", source.name)
        put("sourceIdentity", sourceIdentity.name)
        put("acquisitionType", acquisitionType.name)
        put("sourceGeneration", sourceGeneration)
        put("sessionId", sessionId ?: JSONObject.NULL)
        put("encoding", format.encoding)
        put("width", format.width)
        put("height", format.height)
        put("orientationDegrees", format.orientationDegrees)
        put("arrivalNanos", timing.arrivalNanos)
        put("arrivalClock", timing.arrivalClock)
        put("deviceTime", timing.deviceTime ?: JSONObject.NULL)
        put("deviceClock", timing.deviceClock ?: JSONObject.NULL)
        put("syntheticTimestamps", timing.synthetic)
        put("frameAgeNanos", age ?: JSONObject.NULL)
        put("cameraMode", cameraMode)
        if (calibration.isNotEmpty()) put("calibration", JSONObject(calibration))
        units?.let { put("units", it) }
    }

    private fun safeName(name: String): String {
        require(name.length in 1..200 && name != "." && name != ".." &&
            name.none { it == '/' || it == '\\' || it == ':' || it.isISOControl() })
        return name
    }

    private fun sync(file: File, bytes: ByteArray) = file.outputStream().use { stream ->
        require(bytes.isNotEmpty())
        stream.write(bytes)
        stream.fd.sync()
    }

    private inline fun write(pair: CapturePair, item: String, block: () -> Unit) {
        try { block() } catch (e: Exception) { throw failure(pair, item, e) }
    }

    private fun failure(pair: CapturePair, item: String, error: Exception) = CaptureException(
        DiagnosticEvent(Stage.STORAGE, Code.CAPTURE_WRITE_FAILED, pair.session, null,
            "$item · ${error.javaClass.simpleName} · ${error.message ?: "unknown result"}"), error
    )
}
