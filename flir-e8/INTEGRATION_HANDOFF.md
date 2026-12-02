# `:flir-e8` Integration Handoff

## 1. Target Hardware & Physical Setup
- **Camera:** FLIR E8 (including Wi-Fi), Part number `63908-0805`, Software version `3.12.0` (**Officially documented**).
- **Physical Connection:** Camera USB Micro-B -> USB-A-to-USB-C OTG -> Android phone USB-C (Android operates as USB Host).

## 2. FLIR APP1 / FFF Container & Radiometric Extraction
- **JPEG APP1 Segmentation (`FlirFffParser`):** Reassembles multi-segment `FLIR\0` APP1 chunks (`chunkIndex`, `chunkCount`), rejecting missing, duplicate, out-of-range, or inconsistent counts with a 16 MiB safety cap (**Implemented and unit-tested** with synthetic fixtures; **Documented but not E8-verified**).
- **FFF Container & Directory:** Parses 64-byte `FFF\0` header, big-endian directory offset/count, and 32-byte record entries (`0x0001` RawData, `0x000E` EmbeddedImage, `0x0020` CameraInfo, `0x0021` MeasurementInfo, `0x0022` PaletteInfo, `0x0023` TextInfo, `0x002E` ParameterInfo) (**Implemented and unit-tested**).
- **RawData Extraction:** Extracts width/height from RawData header, detects PNG vs raw 16-bit LE samples, validates payload length (`width * height * 2`), and preserves raw counts separately from rendered JPEG pixels (**Implemented and unit-tested**).
- **Radiometric Temperature Conversion:** **Unsupported / Not established** — Planck/calibration constants are not invented; raw 16-bit counts are never presented as degrees Celsius.

## 3. EXIF Metadata, Classification & Pairing
- **EXIF (`FlirImageImporter`):** Endian-aware (`II`/`MM`) TIFF parser extracting `Make`, `Model`, `Orientation`, `DateTimeOriginal`, `SubSecTimeOriginal`, and `OffsetTimeOriginal`. Naive timestamps without timezone offsets are never silently treated as UTC (**Implemented and unit-tested**).
- **Classification (`FlirImageKind`):** Requires a validated FFF container + `RawData` record for `RADIOMETRIC_THERMAL`; requires FLIR provenance for `VISIBLE_JPEG`; returns `UNKNOWN` when uncertain (**Implemented and unit-tested**).
- **Pairing (`FlirPairImporter`):** Distinguishes `DEVICE_ASSOCIATED` vs `INDEPENDENT_TIMESTAMP_MATCHED`, derives timestamps from validated EXIF metadata when available, and rejects MSX composites or missing/skewed timestamps (**Implemented and unit-tested**).

## 4. References & Licences
- ExifTool `FLIR.pm` (Artistic-2.0 / GPL) — FFF container, APP1 segmentation, record IDs.
- GDAL JPEG/FLIR driver (MIT/X) — `FLIR_RAW_THERMAL_IMAGE` and 16-bit/PNG raw thermal handling.
- `Kofen/FlirImageExtractor` & `ITVRoC/FlirImageExtractor` & `v0l/thermview` & `gtatters/Thermimage` — studied for format assumptions; not ported blindly to `63908-0805`.

## 5. Build & Verification Status
- **Local Gradle:** **BLOCKED** (`ANDROID_HOME` / `local.properties` not configured on this machine).
- **Cloud CI:** GitHub Actions (`.github/workflows/android-build.yml`) on PR #3 (`branchg` -> `main`).
- **Physical Hardware:** **Pending physical hardware verification** on FLIR E8 `63908-0805`.
