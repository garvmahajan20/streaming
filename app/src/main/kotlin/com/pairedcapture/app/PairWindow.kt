package com.pairedcapture.app

import com.streaming.capture.api.ANDROID_ARRIVAL_CLOCK
import com.streaming.capture.api.Code
import com.streaming.capture.api.Feed
import com.streaming.capture.api.FrameTiming
import com.streaming.capture.api.PreviewFrame
import java.util.ArrayDeque
import kotlin.math.abs

internal const val ARRIVAL_CLOCK = ANDROID_ARRIVAL_CLOCK
internal const val MAX_AGE_NANOS = 600_000_000L
internal const val MAX_OFFSET_NANOS = 100_000_000L

internal data class PairAssessment(
    val thermal: PreviewFrame?,
    val visible: PreviewFrame?,
    val thermalAge: Long?,
    val visibleAge: Long?,
    val offset: Long?,
    val problem: Code?
) {
    fun detail(): String {
        fun timing(frame: PreviewFrame?, age: Long?): String =
            frame?.timing?.let {
                "age ${age?.millis() ?: "unknown"}, arrival ${it.arrivalNanos} ns (${it.arrivalClock}), " +
                    "device time ${it.deviceTime ?: "unknown"} (${it.deviceClock ?: "unknown"})"
            } ?: "no frame"
        return "Thermal: ${timing(thermal, thermalAge)}. Visible: ${timing(visible, visibleAge)}. " +
            "Offset: ${offset?.millis() ?: "unknown"}. Limit: ${MAX_OFFSET_NANOS.millis()}. " +
            "Freshness limit: ${MAX_AGE_NANOS.millis()}."
    }
}

internal fun Long.millis(): String = "${this / 1_000_000} ms"
internal fun FrameTiming.ageAt(now: Long): Long? =
    if (arrivalClock == ARRIVAL_CLOCK && arrivalNanos in 0..now) now - arrivalNanos else null

internal class PairWindow {
    private val thermal = ArrayDeque<PreviewFrame>()
    private val visible = ArrayDeque<PreviewFrame>()

    fun clear() {
        thermal.clear()
        visible.clear()
    }

    fun add(frame: PreviewFrame) {
        val queue = when (frame.feed) {
            Feed.THERMAL -> thermal
            Feed.VISIBLE -> visible
            Feed.MSX -> return
        }
        if (queue.lastOrNull()?.sourceGeneration?.let { it != frame.sourceGeneration } == true) queue.clear()
        if (queue.size == 24) queue.removeFirst()
        queue.addLast(frame)
    }

    fun assess(session: String?, now: Long, latestOnly: Boolean = false, preferRecent: Boolean = false): PairAssessment {
        val left = thermal.filter { it.session == session }
        val right = visible.filter { it.session == session }
        val latestLeft = left.lastOrNull()
        val latestRight = right.lastOrNull()
        fun fresh(frame: PreviewFrame) = frame.timing.ageAt(now)?.let { it <= MAX_AGE_NANOS } == true
        fun assessment(a: PreviewFrame?, b: PreviewFrame?, code: Code?): PairAssessment {
            val ageA = a?.timing?.ageAt(now)
            val ageB = b?.timing?.ageAt(now)
            val offset = if (ageA != null && ageB != null) abs(ageA - ageB) else null
            return PairAssessment(a, b, ageA, ageB, offset, code)
        }
        if (latestLeft == null || latestRight == null || !fresh(latestLeft) || !fresh(latestRight)) {
            return assessment(latestLeft, latestRight, Code.PAIR_UNAVAILABLE)
        }
        val candidates = if (latestOnly) listOf(assessment(latestLeft, latestRight, null))
        else left.filter(::fresh).flatMap { a ->
            right.filter(::fresh).map { b -> assessment(a, b, null) }
        }
        if (preferRecent) {
            val recent = candidates.filter { (it.offset ?: Long.MAX_VALUE) <= MAX_OFFSET_NANOS }
                .minWithOrNull(compareBy<PairAssessment> { maxOf(it.thermalAge!!, it.visibleAge!!) }.thenBy { it.offset })
            if (recent != null) return recent
        }
        val best = candidates.minWithOrNull(
            compareBy<PairAssessment> { it.offset ?: Long.MAX_VALUE }
                .thenBy { maxOf(it.thermalAge ?: Long.MAX_VALUE, it.visibleAge ?: Long.MAX_VALUE) }
        ) ?: return assessment(latestLeft, latestRight, Code.PAIR_UNAVAILABLE)
        return if (best.offset != null && best.offset <= MAX_OFFSET_NANOS) best
        else best.copy(problem = Code.PAIR_TOO_FAR_APART)
    }
}
