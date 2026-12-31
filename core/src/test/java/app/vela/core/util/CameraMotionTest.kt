package app.vela.core.util

import app.vela.core.model.LatLng
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraMotionTest {
    private val palermo = LatLng(-34.588, -58.430)
    private val nearbyPoi = LatLng(-34.586, -58.428) // ~290 m
    private val neighborhoodSpot = LatLng(-34.576, -58.422) // ~1.5 km
    private val acrossCity = LatLng(-34.642, -58.430) // ~6 km
    private val baCenter = LatLng(-34.6037, -58.3816) // ~4.8 km from Palermo
    private val marDelPlata = LatLng(-38.0055, -57.5426) // ~388 km from Buenos Aires
    private val argentinaCenter = LatLng(-38.4161, -63.6167) // ~630 km from Buenos Aires

    @Test fun `nearby poi tap eases smoothly without flying`() {
        val p = CameraMotion.plan(palermo, 16.0, nearbyPoi, 16.0)
        assertFalse(p.fly)
        assertTrue("duration ${p.durationMs} should be in 300..500", p.durationMs in 300..500)
    }

    @Test fun `neighborhood search eases smoothly`() {
        val p = CameraMotion.plan(palermo, 15.5, neighborhoodSpot, 15.5)
        assertFalse(p.fly)
        assertTrue(p.durationMs in CameraMotion.EASE_MIN_MS..CameraMotion.EASE_MAX_MS)
    }

    @Test fun `across-city search at street zoom flies smoothly`() {
        val p = CameraMotion.plan(palermo, 15.5, acrossCity, 15.5)
        assertTrue(p.fly)
        assertTrue(p.durationMs in CameraMotion.FLY_MIN_MS..CameraMotion.FLY_MAX_MS)
    }

    @Test fun `searching current city eases out without overshoot`() {
        val p = CameraMotion.plan(palermo, 15.5, baCenter, 11.5)
        assertFalse(p.fly)
        assertTrue(p.durationMs in CameraMotion.EASE_MIN_MS..CameraMotion.EASE_MAX_MS)
    }

    @Test fun `searching current country eases out without overshoot`() {
        val p = CameraMotion.plan(baCenter, 15.5, argentinaCenter, 6.5)
        assertFalse(p.fly)
        assertTrue(p.durationMs in CameraMotion.EASE_MIN_MS..CameraMotion.EASE_MAX_MS)
    }

    @Test fun `searching far city flies over`() {
        val p = CameraMotion.plan(baCenter, 15.5, marDelPlata, 11.5)
        assertTrue(p.fly)
        assertTrue(p.durationMs in CameraMotion.FLY_MIN_MS..CameraMotion.FLY_MAX_MS)
    }

    @Test fun `zooming in from wide view eases directly`() {
        val p = CameraMotion.plan(argentinaCenter, 5.0, baCenter, 11.5)
        assertFalse(p.fly)
        assertTrue(p.durationMs in CameraMotion.EASE_MIN_MS..CameraMotion.EASE_MAX_MS)
    }

    @Test fun `clusterExtentZoom handles colocated, tight, and metro clusters`() {
        assertNull(CameraMotion.clusterExtentZoom(listOf(palermo, palermo), 360.0, 320.0))

        // ~20 m apart: would over-zoom past MAX_SEARCH_FIT_ZOOM without a cap.
        val tight = listOf(palermo, LatLng(palermo.lat + 0.00018, palermo.lng))
        val tightZoom = CameraMotion.clusterExtentZoom(tight, 360.0, 320.0)!!
        assertTrue("expected > ${CameraMotion.MAX_SEARCH_FIT_ZOOM}, got $tightZoom", tightZoom > CameraMotion.MAX_SEARCH_FIT_ZOOM)

        // ~3 km apart: comfortably wider than MAX_SEARCH_FIT_ZOOM.
        val wide = listOf(palermo, LatLng(palermo.lat + 0.027, palermo.lng))
        val wideZoom = CameraMotion.clusterExtentZoom(wide, 360.0, 320.0)!!
        assertTrue("expected < ${CameraMotion.MAX_SEARCH_FIT_ZOOM}, got $wideZoom", wideZoom < CameraMotion.MAX_SEARCH_FIT_ZOOM)
    }

    @Test fun `focusZoom preserves street zoom locally, honors explicit zoom, and resets on fly or no sheet`() {
        assertEquals(11.5, CameraMotion.focusZoom(17.5, 15.5, 11.5, sheetVisible = true, fly = false), 0.0)
        assertEquals(17.5, CameraMotion.focusZoom(17.5, 15.5, null, sheetVisible = true, fly = false), 0.0)
        assertEquals(19.0, CameraMotion.focusZoom(20.5, 15.5, null, sheetVisible = true, fly = false), 0.0)
        assertEquals(15.5, CameraMotion.focusZoom(13.0, 15.5, null, sheetVisible = true, fly = false), 0.0)
        assertEquals(15.5, CameraMotion.focusZoom(17.5, 15.5, null, sheetVisible = true, fly = true), 0.0)
        assertEquals(14.5, CameraMotion.focusZoom(17.5, 14.5, null, sheetVisible = false, fly = false), 0.0)
    }
}
