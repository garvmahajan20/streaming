# `:flir-e8` Integration Handoff

## 1. Module Purpose and Ownership
- **Owner:** Garv
- **Purpose:** Provides the Android USB host transport, session/buffer safety, structured diagnostics, and replaceable protocol boundary for the FLIR E8 camera, implementing `:capture-api`'s `E8Source` contract.
- **Scope:** Exclusively `flir-e8/`. Does not touch `:app`, `:capture-api`, root Gradle files, or simulator/UI code.

## 2. Module Dependencies (`flir-e8/build.gradle.kts`)
- **VERIFIED:** `project(":capture-api")`
- **VERIFIED:** `org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1`
- **VERIFIED:** `org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1`
- **VERIFIED (test):** `junit:junit:4.13.2`, `org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.1`

## 3. Public Implementation Entry Points
- `com.streaming.flir.e8.E8SourceImpl` (implements `E8Source`)
- `com.streaming.flir.e8.usb.AndroidUsbTransport` (implements `UsbTransport`)
- `com.streaming.flir.e8.protocol.UnimplementedE8ProtocolAdapter` (default `E8ProtocolAdapter` until hardware protocol is verified)
- `com.streaming.flir.e8.diagnostics.InMemoryDiagnosticSink` (implements `E8DiagnosticSink`)

## 4. Assumed `:capture-api` Contract (**ASSUMED — UNVERIFIED**)
Because `:capture-api` is not yet present in `streaming`, `E8SourceImpl` assumes:
- `com.streaming.capture.api.E8Source`:
  - `val state: StateFlow<E8State>`
  - `val thermalPreview: Flow<PreviewFrame>`
  - `val visiblePreview: Flow<PreviewFrame>`
  - `suspend fun connect()`
  - `suspend fun capturePair(): CapturePair`
  - `suspend fun disconnect()`
- `com.streaming.capture.api.E8State`: `Disconnected`, `Connecting`, `Streaming`, `Error(message: String)`
- `com.streaming.capture.api.PreviewFrame`: `(source: String, width: Int, height: Int, encoding: String, orientationDegrees: Int, timestampMonotonicNanos: Long, sessionId: String, bytes: ByteArray)`
- `com.streaming.capture.api.CapturePair`: `(thermal: PreviewFrame, visible: PreviewFrame, capturedAtMonotonicNanos: Long)`

## 5. Required Gradle Inclusion & Android Manifest Configuration
- **Root `settings.gradle.kts` (Utsav):** Add `include(":flir-e8")`.
- **Android Manifest (`flir-e8/src/main/AndroidManifest.xml`) — VERIFIED:** Declares `<uses-feature android:name="android.hardware.usb.host" android:required="true" />`.

## 6. How Utsav Should Wire the Real Implementation
```kotlin
val usbTransport = AndroidUsbTransport(context)
val protocolAdapter = UnimplementedE8ProtocolAdapter() // Replace once E8 protocol is verified
val e8Source: E8Source = E8SourceImpl(
    usbTransport = usbTransport,
    protocolAdapter = protocolAdapter
)
```

## 7. Implementation Status
- **VERIFIED (static):** Replaceable `UsbTransport` & `AndroidUsbTransport` (enumeration, async `PendingIntent` permission, open, claim/release, attach/detach), `E8SessionManager` (monotonic clock, session tokens, buffer invalidation), `E8Diagnostics` (all 19 codes), `E8SourceImpl` (lifecycle, cancellation, stall/timeout detection, resource cleanup), and 21 unit tests in `E8SourceTest.kt`.
- **PLACEHOLDER:** `UnimplementedE8ProtocolAdapter` honestly reports `STREAM_MODE_UNAVAILABLE` / `PAIR_UNAVAILABLE` without inventing a proprietary FLIR protocol or falling back to simulation.
- **PENDING (Hardware):** Physical FLIR E8 + Android phone verification of VID/PID, USB endpoints, supported live/still modes, native dimensions/encodings, and real-device reconnects.
