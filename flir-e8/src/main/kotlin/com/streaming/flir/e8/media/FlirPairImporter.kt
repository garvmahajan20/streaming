package com.streaming.flir.e8.media

import com.streaming.flir.e8.diagnostics.DiagnosticCode

enum class AcquisitionProvenance {
    USB_DEVICE_ASSOCIATED,
    INDEPENDENT_IMPORT,
    UNKNOWN
}

enum class ImportedPairMethod {
    DEVICE_ASSOCIATED,
    INDEPENDENT_TIMESTAMP_MATCHED
}

data class ImportedCameraImage(
    val originalBytes: ByteArray,
    val metadata: FlirImageMetadata,
    val provenance: AcquisitionProvenance,
    val captureTimestampMs: Long?,
    val sourceLabel: String? = null
)

sealed interface ImportedPairResult {
    data class Paired(
        val thermal: ImportedCameraImage,
        val visible: ImportedCameraImage,
        val method: ImportedPairMethod,
        val timestampDeltaMs: Long
    ) : ImportedPairResult

    data class Unpaired(
        val code: DiagnosticCode,
        val reason: String
    ) : ImportedPairResult
}

/**
 * Pairs imported thermal and visible images without mislabeling
 * independently imported images as simultaneous or device-associated.
 */
object FlirPairImporter {

    fun pair(
        thermalCandidate: ImportedCameraImage,
        visibleCandidate: ImportedCameraImage,
        maxSkewMs: Long = 2_000L
    ): ImportedPairResult {
        if (thermalCandidate.metadata.kind == FlirImageKind.MSX_OR_COMPOSITE ||
            visibleCandidate.metadata.kind == FlirImageKind.MSX_OR_COMPOSITE
        ) {
            return ImportedPairResult.Unpaired(
                code = DiagnosticCode.PAIR_UNAVAILABLE,
                reason = "MSX/composite image cannot be treated as an independent thermal/visible pair"
            )
        }

        if (thermalCandidate.metadata.kind != FlirImageKind.RADIOMETRIC_THERMAL) {
            return ImportedPairResult.Unpaired(
                code = DiagnosticCode.PAIR_UNAVAILABLE,
                reason = "Thermal candidate is ${thermalCandidate.metadata.kind}, expected RADIOMETRIC_THERMAL"
            )
        }

        if (visibleCandidate.metadata.kind != FlirImageKind.VISIBLE_JPEG) {
            return ImportedPairResult.Unpaired(
                code = DiagnosticCode.PAIR_UNAVAILABLE,
                reason = "Visible candidate is ${visibleCandidate.metadata.kind}, expected VISIBLE_JPEG"
            )
        }

        val tMs = thermalCandidate.captureTimestampMs ?: thermalCandidate.metadata.timestamp?.epochMillisUtc
        val vMs = visibleCandidate.captureTimestampMs ?: visibleCandidate.metadata.timestamp?.epochMillisUtc
        if (tMs == null || vMs == null) {
            return ImportedPairResult.Unpaired(
                code = DiagnosticCode.PAIR_UNAVAILABLE,
                reason = "Cannot pair images with missing or timezone-less capture timestamps"
            )
        }

        val deltaMs = kotlin.math.abs(tMs - vMs)
        if (deltaMs > maxSkewMs) {
            return ImportedPairResult.Unpaired(
                code = DiagnosticCode.PAIR_TOO_FAR_APART,
                reason = "Capture timestamps differ by ${deltaMs}ms (max ${maxSkewMs}ms)"
            )
        }

        val method = if (thermalCandidate.provenance == AcquisitionProvenance.USB_DEVICE_ASSOCIATED &&
            visibleCandidate.provenance == AcquisitionProvenance.USB_DEVICE_ASSOCIATED
        ) {
            ImportedPairMethod.DEVICE_ASSOCIATED
        } else {
            ImportedPairMethod.INDEPENDENT_TIMESTAMP_MATCHED
        }

        return ImportedPairResult.Paired(
            thermal = thermalCandidate,
            visible = visibleCandidate,
            method = method,
            timestampDeltaMs = deltaMs
        )
    }
}
