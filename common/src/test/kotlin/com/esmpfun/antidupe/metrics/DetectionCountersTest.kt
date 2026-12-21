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
        DetectionCounters.recordPreventionBlock("rail", "piston_drop")
        DetectionCounters.recordPreventionBlock("container_desync", "broken")
        DetectionCounters.recordPreventionBlock("container_desync", "broken")
        DetectionCounters.recordPreventionBlock("container_desync", "teleport")

        val snap = DetectionCounters.captureForUpload(nowNanos = 1_000L)
        assertEquals(2L, snap.detections)
        assertEquals(4L, snap.itemsRemoved)
        assertEquals(mapOf("BALANCE_DISCREPANCY" to 2L), snap.byType)
        assertEquals(mapOf("rail" to 1L, "container_desync" to 3L), snap.preventionBlocks)
        assertEquals(
            mapOf(
                "rail:piston_drop" to 1L,
                "container_desync:broken" to 2L,
                "container_desync:teleport" to 1L
            ),
            snap.preventionReasons
        )

        // New events arrive while the HTTP upload is in flight.
        DetectionCounters.recordDetection("FORGED_MARK", "HIGH", "BEACON")
        DetectionCounters.recordItemsRemoved("DIAMOND_BLOCK", 1)
        DetectionCounters.recordPreventionBlock("reverted_placement", "roots")

        // Re-reading within the reuse window returns the exact same snapshot.
        assertEquals(snap, DetectionCounters.captureForUpload(nowNanos = 1_500L))

        DetectionCounters.commitFlush()
        assertEquals(1L, DetectionCounters.detections().toLong())
        assertEquals(1L, DetectionCounters.itemsRemoved().toLong())
        assertEquals(mapOf("FORGED_MARK" to 1), DetectionCounters.byType().mapValues { it.value.toInt() })
        assertEquals(mapOf("reverted_placement" to 1), DetectionCounters.preventionBlocks().mapValues { it.value.toInt() })
        assertEquals(mapOf("reverted_placement:roots" to 1), DetectionCounters.preventionReasons().mapValues { it.value.toInt() })

        // Session summary keeps counts across flushes until reset().
        assertEquals(
            "container_desync=3 (broken=2, teleport=1), rail=1 (piston_drop=1), reverted_placement=1 (roots=1)",
            DetectionCounters.formatSessionPreventionSummary()
        )
        val session = DetectionCounters.sessionSnapshot()
        assertEquals(3L, session.detections)
        assertEquals(5L, session.itemsRemoved)
        assertEquals(mapOf("BALANCE_DISCREPANCY" to 2L, "FORGED_MARK" to 1L), session.byType)
        DetectionCounters.reset()
        assertEquals("", DetectionCounters.formatSessionPreventionSummary())
        assertEquals(emptyMap(), DetectionCounters.preventionReasons())
    }
}
