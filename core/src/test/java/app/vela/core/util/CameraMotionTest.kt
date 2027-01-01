package app.vela.core.util

import app.vela.core.model.LatLng
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraMotionTest {
    private val davis = LatLng(38.5449, -121.7405)
    private val nearbyPoi = LatLng(38.5469, -121.7385) // ~280 m
    private val neighborhoodSpot = LatLng(38.5569, -121.7325) // ~1.5 km
    private val acrossCity = LatLng(38.5989, -121.7405) // ~6 km
    private val sacDowntown = LatLng(38.5816, -121.4944) // ~22 km from Davis
    private val sanFrancisco = LatLng(37.7749, -122.4194) // ~104 km from Davis
    private val california = LatLng(36.7783, -119.4179) // ~284 km from Davis
    private val usCenter = LatLng(39.8283, -98.5795) // ~2,000 km from Davis
    private val woodland = LatLng(38.6785, -121.7733) // ~15 km from Davis

    @Test fun `nearby poi tap eases smoothly without flying`() {
        val p = CameraMotion.plan(davis, 16.0, nearbyPoi, 16.0)
        assertFalse(p.fly)
        assertTrue("duration ${p.durationMs} should be in 300..500", p.durationMs in 300..500)
    }

    @Test fun `neighborhood search eases smoothly`() {
        val p = CameraMotion.plan(davis, 15.5, neighborhoodSpot, 15.5)
        assertFalse(p.fly)
        assertTrue(p.durationMs in CameraMotion.EASE_MIN_MS..CameraMotion.EASE_MAX_MS)
    }

    @Test fun `across-city search at street zoom flies smoothly`() {
        val p = CameraMotion.plan(davis, 15.5, acrossCity, 15.5)
        assertTrue(p.fly)
        assertTrue(p.durationMs in CameraMotion.FLY_MIN_MS..CameraMotion.FLY_MAX_MS)
    }

    @Test fun `searching surrounding city eases out without overshoot`() {
        val p = CameraMotion.plan(davis, 15.5, woodland, 11.5)
        assertFalse(p.fly)
        assertTrue(p.durationMs in CameraMotion.EASE_MIN_MS..CameraMotion.EASE_MAX_MS)
    }

    @Test fun `searching enclosing state eases out without overshoot`() {
        val p = CameraMotion.plan(davis, 15.5, california, 6.5)
        assertFalse(p.fly)
        assertTrue(p.durationMs in CameraMotion.EASE_MIN_MS..CameraMotion.EASE_MAX_MS)
    }

    @Test fun `searching far city flies over`() {
        val p = CameraMotion.plan(davis, 15.5, sanFrancisco, 11.5)
        assertTrue(p.fly)
        assertTrue(p.durationMs in CameraMotion.FLY_MIN_MS..CameraMotion.FLY_MAX_MS)
    }

    @Test fun `zooming in from wide view eases directly`() {
        val p = CameraMotion.plan(usCenter, 5.0, sacDowntown, 11.5)
        assertFalse(p.fly)
        assertTrue(p.durationMs in CameraMotion.EASE_MIN_MS..CameraMotion.EASE_MAX_MS)
    }

    @Test fun `clusterExtentZoom handles colocated, tight, and metro clusters`() {
        assertNull(CameraMotion.clusterExtentZoom(listOf(davis, davis), 360.0, 320.0))

        // ~20 m apart: would over-zoom past MAX_SEARCH_FIT_ZOOM without a cap.
        val tight = listOf(davis, LatLng(davis.lat + 0.00018, davis.lng))
        val tightZoom = CameraMotion.clusterExtentZoom(tight, 360.0, 320.0)!!
        assertTrue("expected > ${CameraMotion.MAX_SEARCH_FIT_ZOOM}, got $tightZoom", tightZoom > CameraMotion.MAX_SEARCH_FIT_ZOOM)

        // ~3 km apart: comfortably wider than MAX_SEARCH_FIT_ZOOM.
        val wide = listOf(davis, LatLng(davis.lat + 0.027, davis.lng))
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
