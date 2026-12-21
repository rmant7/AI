package ai.localstudio.app.travel

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TravelDedupTest {
    private fun venue(id: String, name: String, lat: Double, lon: Double, status: String) = TravelVenue(
        id = id, city = "Kaunas", category = "zoo", indoor = false, free = false, status = status,
        description = "", card = "[$id] $name | category: zoo | Kaunas, Lithuania\nMap: $lat,$lon", fields = emptyList(),
    )

    @Test
    fun lithuanianZooIsZooOfLithuania() {
        val ours = venue("kaunas/lithuanian-zoo", "Lithuanian Zoo (Lietuvos zoologijos sodas)", 54.90183, 23.95278, "verified")
        val osm = venue("kaunas/osm-w24358857", "Zoo of Lithuania", 54.90181, 23.95456, "osm")
        assertTrue(TravelGuideAnswerer.sameRealPlace(ours, osm))
    }

    @Test
    fun twoLithuanianMuseumsCloseByStayTwo() {
        val ours = venue("kaunas/aviation-museum", "Lithuanian Aviation Museum", 54.90, 23.95, "verified")
        val osm = venue("kaunas/osm-n1", "Lithuanian Sea Museum", 54.9005, 23.9505, "osm")
        assertFalse(TravelGuideAnswerer.sameRealPlace(ours, osm))
    }
}
