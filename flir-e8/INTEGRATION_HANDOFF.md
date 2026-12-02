# `:flir-e8` Integration Handoff

## 1. Target Hardware & Physical Setup
- **Camera:** FLIR E8 2.0L (Part number: `63908-0805`, Software version: `3.12.0`)
- **Physical Connection:** Camera USB Micro-B data port -> USB-A-to-USB-C OTG adapter -> Android phone USB-C port (Android operates as USB Host).

## 2. Technical Investigation Findings (FLIR Documentation)
- **UVC Streaming:** **Unsupported** — Classic FLIR Ex-series (`63908-0805`) does not expose a standard USB Video Class (UVC) webcam stream to Android.
- **Wi-Fi Video Streaming:** **Unsupported** — FLIR Ex-series does not stream live video over Wi-Fi.
- **FLIR Mobile SDK (Android):** **Unsupported for E8** — Targets FLIR ONE and embedded Thermal by FLIR modules; Desktop Atlas SDK targets Windows/.NET.
- **Primary USB Mode:** **Documented (Pending physical verification)** — Exposes USB Mass Storage for saved 14-bit radiometric JPEGs; live tethering on PC uses legacy proprietary FLIR Tools USB interfaces.
- **Acquisition Architecture Selected:** Replaceable `UsbTransport` + `E8ProtocolAdapter` boundary with full USB descriptor discovery (`UsbDiscoveryReport`) and honest `UnimplementedE8ProtocolAdapter` until physical E8 descriptors are observed on Android.

## 3. Module Purpose, Dependencies & Entry Points
- **Owner:** Garv (`flir-e8/` only).
- **Dependencies:** `project(":capture-api")`, `kotlinx-coroutines-core:1.8.1`, `kotlinx-coroutines-android:1.8.1`, `junit:4.13.2`, `kotlinx-coroutines-test:1.8.1`.
- **Entry Points:** `E8SourceImpl`, `AndroidUsbTransport`, `UnimplementedE8ProtocolAdapter`, `InMemoryDiagnosticSink`, `UsbDiscoveryReport`.
- **Manifest:** `flir-e8/src/main/AndroidManifest.xml` declares `android.hardware.usb.host`.

## 4. Capability & Verification Status
- **USB Host / Enumeration / Async Permission / Open / Claim / Detach:** Implemented and unit-tested (`FakeUsbTransport`), **Pending physical hardware verification**.
- **USB Descriptor Discovery (`UsbDiscoveryReport`):** Implemented and unit-tested (`UsbDiscoveryReportTest`), **Pending physical hardware verification**.
- **Session Isolation / Buffer Ownership / Stall & Timeout Diagnostics:** Implemented and unit-tested (`E8SourceTest`, 21 scenarios), **Pending physical hardware verification**.
- **FLIR E8 Live / Paired Still Protocol:** **Pending investigation** on physical hardware (honest placeholder `UnimplementedE8ProtocolAdapter`).

## 5. Hardware Verification Instructions
1. Build debug APK via GitHub Actions (`.github/workflows/android-build.yml`) or local Android SDK (`./gradlew :app:assembleDebug`).
2. Connect FLIR E8 2.0L (`63908-0805`) via USB Micro-B -> USB-A-to-USB-C OTG to the Android phone.
3. Grant USB host permission when prompted and export the diagnostic report from the app to record observed VID/PID, interface classes, and endpoints.
