package com.mobilerun.portal.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VirtualTouchGeometryTest {
    @Test
    fun validatesBoundsAndPreventsDuplicateRapidTaps() {
        assertNull(VirtualTouchGeometry.validatePoint(100, 200, 1080, 2400))
        assertNotNull(VirtualTouchGeometry.validatePoint(-1, 200, 1080, 2400))
        assertNotNull(VirtualTouchGeometry.validatePoint(1080, 200, 1080, 2400))
        assertNotNull(VirtualTouchGeometry.validatePoint(0, 0, 0, 0))

        val guard = VirtualTouchGeometry.DuplicateTapGuard(minIntervalMs = 250L)
        assertTrue(guard.shouldAllow(500, 800, 1_000L))
        assertFalse(guard.shouldAllow(505, 804, 1_100L))
        assertTrue(guard.shouldAllow(505, 804, 1_300L))
        assertTrue(guard.shouldAllow(100, 100, 1_350L))
    }

    @Test
    fun computesScrollVectorsInsideScreen() {
        val down = VirtualTouchGeometry.scrollVector("DOWN", 1000, 2000)
        assertTrue(down.startY > down.endY)
        assertEquals(500, down.startX)

        val up = VirtualTouchGeometry.scrollVector("UP", 1000, 2000)
        assertTrue(up.startY < up.endY)

        val right = VirtualTouchGeometry.scrollVector("RIGHT", 1000, 2000)
        assertTrue(right.startX > right.endX)
    }
}
