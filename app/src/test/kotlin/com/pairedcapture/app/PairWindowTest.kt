package com.pairedcapture.app

import com.streaming.capture.api.Code
import com.streaming.capture.api.Feed
import com.streaming.capture.api.FrameTiming
import com.streaming.capture.api.ImageFormat
import com.streaming.capture.api.OwnedBytes
import com.streaming.capture.api.PreviewFrame
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PairWindowTest {
    @Test fun selectsNearestFreshPair() {
        val window = PairWindow()
        window.add(frame(Feed.THERMAL, 740))
        window.add(frame(Feed.VISIBLE, 749))
        window.add(frame(Feed.THERMAL, 970))
        window.add(frame(Feed.VISIBLE, 930))
        val selection = window.assess("current", ns(1000))
        assertNull(selection.problem)
        assertEquals(ns(9), selection.offset)
        assertEquals(ns(740), selection.thermal?.timing?.arrivalNanos)
    }

    @Test fun staleFrozenFeedDisablesPairingButPreservesOtherFeed() {
        for (stale in listOf(Feed.THERMAL, Feed.VISIBLE)) {
            val window = PairWindow()
            val healthy = if (stale == Feed.THERMAL) Feed.VISIBLE else Feed.THERMAL
            window.add(frame(stale, 300))
            window.add(frame(healthy, 990))
            val selection = window.assess("current", ns(1000))
            assertEquals(Code.PAIR_UNAVAILABLE, selection.problem)
            assertEquals(ns(10), if (healthy == Feed.THERMAL) selection.thermalAge else selection.visibleAge)
        }
    }

    @Test fun excludesLateFramesAndComposite() {
        val window = PairWindow()
        window.add(frame(Feed.THERMAL, 990, "old"))
        window.add(frame(Feed.VISIBLE, 990, "current"))
        window.add(frame(Feed.MSX, 990, "current"))
        assertEquals(Code.PAIR_UNAVAILABLE, window.assess("current", ns(1000)).problem)
        window.add(frame(Feed.THERMAL, 995, "current"))
        assertNull(window.assess("current", ns(1000)).problem)
    }

    @Test fun newSourceGenerationCannotPairWithFramesFromPreviousGeneration() {
        val window = PairWindow()
        val oldThermal = frame(Feed.THERMAL, 950).copy(sourceGeneration = 1)
        window.add(oldThermal)
        window.add(frame(Feed.VISIBLE, 970).copy(sourceGeneration = 3))
        window.add(frame(Feed.THERMAL, 990).copy(sourceGeneration = 2))
        val assessment = window.assess("current", ns(1000))
        assertNull(assessment.problem)
        assertEquals(2L, assessment.thermal?.sourceGeneration)
    }

    @Test fun rejectsLargeOffsetsAndDifferentClocks() {
        val window = PairWindow()
        window.add(frame(Feed.THERMAL, 990))
        window.add(frame(Feed.VISIBLE, 800))
        val selection = window.assess("current", ns(1000))
        assertEquals(ns(190), selection.offset)
        assertEquals(Code.PAIR_TOO_FAR_APART, selection.problem)
        val foreign = frame(Feed.VISIBLE, 992)
        window.add(foreign.copy(timing = foreign.timing.copy(arrivalClock = "other")))
        assertEquals(Code.PAIR_UNAVAILABLE, window.assess("current", ns(1000)).problem)
    }

    @Test fun snapshotsOwnedPayload() {
        val original = byteArrayOf(4, 9)
        val owned = OwnedBytes(original)
        original[0] = 0
        owned.copy()[0] = 1
        assertEquals(4.toByte(), owned.copy()[0])
    }

    private fun ns(ms: Long) = ms * 1_000_000
    private fun frame(feed: Feed, ms: Long, session: String = "current") = PreviewFrame(
        OwnedBytes(byteArrayOf(1)), feed, ImageFormat("PNG", 3, 2, 0),
        FrameTiming(ns(ms), ARRIVAL_CLOCK), session, ms
    )
}
