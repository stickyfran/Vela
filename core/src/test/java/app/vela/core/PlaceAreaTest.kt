package app.vela.core

import app.vela.core.model.CITY_ZOOM
import app.vela.core.model.COUNTRY_ZOOM
import app.vela.core.model.LatLng
import app.vela.core.model.POSTAL_ZOOM
import app.vela.core.model.Place
import app.vela.core.model.areaZoom
import app.vela.core.model.isAreaOrAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** How an area result is told from a place, from what the keyless search entry carries. */
class PlaceAreaTest {
    private val at = LatLng(38.5449, -121.7405)

    @Test fun `a country or a state has no address and frames wide`() {
        assertEquals(COUNTRY_ZOOM, Place(id = "a", name = "Delaware", location = at).areaZoom()!!, 0.0)
    }

    @Test fun `a city or a county carries only its region as the address`() {
        assertEquals(CITY_ZOOM, Place(id = "b", name = "Sacramento", location = at, address = "California").areaZoom()!!, 0.0)
    }

    @Test fun `a postal code says so`() {
        assertEquals(POSTAL_ZOOM, Place(id = "c", name = "Davis, CA 95616", location = at, address = "Davis, CA", category = "Postal code").areaZoom()!!, 0.0)
    }

    @Test fun `a business, an address and a rated place are places`() {
        assertNull(Place(id = "d", name = "Davis Food Co-op", location = at, address = "620 G St, Davis, CA 95616", category = "Grocery store").areaZoom())
        assertNull(Place(id = "e", name = "615 3rd Street", location = at, address = "615 3rd Street, Davis, CA").areaZoom())
        assertNull(Place(id = "f", name = "Somewhere", location = at, rating = 4.2).areaZoom())
    }

    @Test fun `a city with a postal code in its address is still an area, and has no branches`() {
        val lucca = Place(id = "g", name = "Lucca", location = at, address = "55100 Lucca, Province of Lucca, Italy")
        assertNull(lucca.areaZoom())
        assertTrue(lucca.isAreaOrAddress())
        assertTrue(Place(id = "h", name = "Paris", location = at, address = "France").isAreaOrAddress())
        assertTrue(Place(id = "i", name = "Davis, CA 95616", location = at, address = "Davis, CA", category = "Postal code").isAreaOrAddress())
        assertTrue(Place(id = "j", name = "615 3rd Street", location = at, address = "615 3rd Street, Davis, CA").isAreaOrAddress())
    }

    @Test fun `a business, a rated place and Vela's own places are not areas`() {
        assertFalse(Place(id = "k", name = "Davis Food Co-op", location = at, category = "Grocery store").isAreaOrAddress())
        assertFalse(Place(id = "l", name = "Somewhere", location = at, reviewCount = 3).isAreaOrAddress())
        assertFalse(Place(id = "saved:1", name = "Home", location = at).isAreaOrAddress())
    }

    @Test fun `international comma-separated cities frame at city zoom while numberless streets stay null`() {
        assertEquals(CITY_ZOOM, Place(id = "ar1", name = "Buenos Aires", location = at, address = "Buenos Aires, Argentina").areaZoom()!!, 0.0)
        assertEquals(CITY_ZOOM, Place(id = "ar2", name = "Mar del Plata", location = at, address = "Mar del Plata, Provincia de Buenos Aires, Argentina").areaZoom()!!, 0.0)
        assertEquals(CITY_ZOOM, Place(id = "uy1", name = "Montevideo", location = at, address = "Departamento de Montevideo, Uruguay").areaZoom()!!, 0.0)
        assertEquals(CITY_ZOOM, Place(id = "us1", name = "St. Louis", location = at, address = "Missouri, USA").areaZoom()!!, 0.0)
        assertNull(Place(id = "st1", name = "Av. Corrientes", location = at, address = "Av. Corrientes, Buenos Aires, Argentina").areaZoom())
        assertNull(Place(id = "st2", name = "Main St", location = at, address = "Main St, Davis, CA").areaZoom())
    }
}
