package tr.akub.field

import org.junit.Assert.*
import org.junit.Test

class RoutingTest {
    @Test fun trimAgainstSegmentAndDetectDeviation() {
        val points = listOf(Pos(0.0, 0.0), Pos(0.0, 0.01), Pos(0.0, 0.02))
        val road = Road(points, 2224.0, 100.0)
        val p = Pos(0.00026, 0.015)
        val progress = road.progress(p)
        assertTrue(progress.deviation < 30)
        assertEquals(listOf(p, points.last()), progress.remaining(p, points))
        assertTrue(road.progress(Pos(0.00028, 0.015)).deviation > 30)
        assertEquals(3, road.progress(points.last()).next)
        assertEquals(2, road.progress(points[1]).next)
    }

    private val a = Pos(41.677129, 26.555715, 42.0)
    private val b = Pos(41.685, 26.565, 50.0)

    @Test
    fun routesUseLongitudeFirstAndSeparateProfiles() {
        val coords = "26.555715,41.677129;26.565000,41.685000?overview=full&geometries=geojson"
        assertEquals(
            "https://router.project-osrm.org/route/v1/driving/" + coords,
            osrmUrl(TravelMode.DRIVE, a, b),
        )
        assertEquals(
            "https://routing.openstreetmap.de/routed-foot/route/v1/foot/" + coords,
            osrmUrl(TravelMode.WALK, a, b),
        )
    }

    @Test
    fun geoIntentEncodesUntrustedLabels() {
        assertEquals(
            "geo:41.677129,26.555715?q=41.677129,26.555715(%C3%9Cs%20%28A%29%26q%3D1)",
            geoQuery(a, "Üs (A)&q=1"),
        )
    }

    private val response =
        """{"code":"Ok","routes":[{"distance":1234.5,"duration":122,"geometry":{"type":"LineString","coordinates":[[26.555715,41.677129],[26.565,41.685]]}}]}"""

    @Test
    fun decodeRoad() {
        val r = parseRoad(response)
        assertEquals(2, r.points.size)
        assertEquals(a.lat, r.points.first().lat, 0.0)
        assertEquals(b.lon, r.points.last().lon, 0.0)
        assertEquals("1.23 km", roadDistance(r.meters))
        assertEquals("3 dk", roadMinutes(r.seconds))
        assertEquals("450 m", roadDistance(450.0))
    }

    @Test
    fun rejectInvalidRoutes() {
        listOf(
                "{}",
                """{"code":"NoRoute","routes":[]}""",
                response.replace("LineString", "Polygon"),
                response.replace("41.685", "91"),
                response.replace("1234.5", "-1"),
                response.replace("26.565,41.685", "26.565"),
                response.replace("122", "1e999"),
            )
            .forEach { assertTrue(runCatching { parseRoad(it) }.isFailure) }
    }

    @Test
    fun offlineLineUsesTheWgs84ShortestPath() {
        val end = Pos(38.43, 27.15)
        val line = directLine(a, end)
        assertEquals(a, line.first())
        assertEquals(end, line.last())
        assertTrue(line.size > 2)
        assertEquals(
            route(a, end).meters,
            line.zipWithNext().sumOf { (x, y) -> route(x, y).meters },
            .01,
        )
        assertEquals(listOf(a, a), directLine(a, a))
        assertEquals(8.0, route(a, b).delta!!, 0.0)
    }
}
