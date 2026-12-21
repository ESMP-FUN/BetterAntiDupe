package com.esmpfun.antidupe.metrics

import kotlin.test.Test
import kotlin.test.assertEquals

class DetectionCountersTest {

    @Test
    fun `snapshot capture and commitFlush preserve increments recorded during upload`() {
        DetectionCounters.reset()
        DetectionCounters.recordDetection("BALANCE_DISCREPANCY", "HIGH", "DIAMOND_BLOCK")
        DetectionCounters.recordDetection("BALANCE_DISCREPANCY", "HIGH", "DIAMOND_BLOCK")
        DetectionCounters.recordItemsRemoved("DIAMOND_BLOCK", 4)
        DetectionCounters.recordPreventionBlock("rail")

        val snap = DetectionCounters.captureForUpload(nowNanos = 1_000L)
        assertEquals(2L, snap.detections)
        assertEquals(4L, snap.itemsRemoved)
        assertEquals(mapOf("BALANCE_DISCREPANCY" to 2L), snap.byType)
        assertEquals(mapOf("rail" to 1L), snap.preventionBlocks)

        // New events arrive while the HTTP upload is in flight.
        DetectionCounters.recordDetection("FORGED_MARK", "HIGH", "BEACON")
        DetectionCounters.recordItemsRemoved("DIAMOND_BLOCK", 1)

        // Re-reading within the reuse window returns the exact same snapshot.
        assertEquals(snap, DetectionCounters.captureForUpload(nowNanos = 1_500L))

        DetectionCounters.commitFlush()
        assertEquals(1L, DetectionCounters.detections().toLong())
        assertEquals(1L, DetectionCounters.itemsRemoved().toLong())
        assertEquals(mapOf("FORGED_MARK" to 1), DetectionCounters.byType().mapValues { it.value.toInt() })
        assertEquals(emptyMap(), DetectionCounters.preventionBlocks())
    }
}
