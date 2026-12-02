# `:flir-e8` Integration Handoff

## 1. Target Hardware & Physical Setup
- **Camera:** FLIR E8 (including Wi-Fi), Part number `63908-0805`, Software version `3.12.0` (**Officially documented**).
- **Physical Connection:** Camera USB Micro-B -> USB-A-to-USB-C OTG -> Android phone USB-C (Android operates as USB Host).

## 2. Official Documentation & Reference Investigation
- **FLIR E8 (`63908-0805`):**
  - IR resolution `320 x 240`, visible camera `640 x 480`, 14-bit radiometric JPEGs, `Photo as separate JPEG` option, Wi-Fi peer-to-peer/infrastructure modes (**Officially documented**).
  - Ex-Series does **not** stream live video over Wi-Fi; FLIR Tools Mobile imports stored images wirelessly (**Officially documented**).
  - Standard UVC live streaming to Android is **Not established / Unsupported** for `63908-0805`; Desktop Atlas SDK targets Windows/.NET (**Officially documented**).
- **Open-Source / Library References Evaluated:**
  - `jiangdongguo/AndroidUSBCamera` (Apache-2.0) & `libuvc` (BSD) & `droiduvc`: Studied for Android USB host permission, interface/endpoint selection, and disconnect recovery; **not integrated** because FLIR E8 is not confirmed UVC.
  - `ExifInterface` / `metadata-extractor` (Apache-2.0): Evaluated for EXIF/APP1 parsing; implemented lightweight zero-dependency `FlirImageImporter` in `:flir-e8` to avoid unnecessary dependencies.

## 3. Implemented Architecture & Classes
- **USB Transport & Lifecycle:** `UsbTransport`, `AndroidUsbTransport`, `E8SourceImpl`, `E8SessionManager`, `UnimplementedE8ProtocolAdapter`, `E8Diagnostics`, `UsbDiscoveryReport` (**Implemented and unit-tested**; **Pending physical verification**).
- **Image Import & Radiometric Header Detection:** `FlirImageImporter` — validates JPEG SOI/SOF, preserves exact original bytes, parses EXIF orientation, detects FLIR APP1 `FLIR\0`/`FFF\0` headers without inventing calibration values (**Implemented and unit-tested** with synthetic fixtures).
- **Pairing & Provenance:** `FlirPairImporter` — distinguishes `DEVICE_ASSOCIATED` vs `INDEPENDENT_TIMESTAMP_MATCHED`, rejects MSX composites and missing/skewed timestamps (**Implemented and unit-tested**).

## 4. Build & Verification Status
- **Local Gradle:** **BLOCKED** (`ANDROID_HOME` / `local.properties` not configured on this machine).
- **Cloud CI:** GitHub Actions (`.github/workflows/android-build.yml`) on PR #3 (`branchg` -> `main`).
- **Physical Hardware:** **Pending physical verification** on FLIR E8 `63908-0805` + Android OTG.
