package org.mobileagent.v2.app.offline

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mobileagent.v2.marsnative.*

class OfflineRescueControllerTest {
    private class FakeNav : RescueNavFacade {
        override fun parseCoordinate(input: String) = CoordinateDto(31.2, 121.5)
        override fun project(lat: Double, lon: Double, bearingDeg: Double, distanceM: Double) = CoordinateDto(lat + .01, lon + .02)
        override fun distanceAndBearing(fromLat: Double, fromLon: Double, toLat: Double, toLon: Double) = 1.0 to 90.0
        override fun nearestPois(lat: Double, lon: Double, category: RescueCategoryDto, limit: Int) = emptyList<RescuePoiDto>()
        override fun parseGpx(xml: String) = listOf(RouteWaypointDto(0u, 1.0, 2.0, "A", null, null, null))
        override fun buildGpx(name: String, points: List<RouteWaypointDto>, reverse: Boolean) = points.joinToString(",") { it.name.orEmpty() }
        override fun guidance(lat: Double, lon: Double, points: List<RouteWaypointDto>, targetIndex: Int) =
            RouteGuidanceDto(0u, targetIndex.toUInt(), 10.0, 90.0, "东", 10.0, 0.0)
        override fun close() = Unit
    }
    @Test fun `coordinate parse and generated waypoint`() {
        val c = OfflineRescueController(FakeNav())
        val parsed = c.parseCoordinate("31°12'N 121°30'E")
        assertEquals("31.200000, 121.500000", OfflineRescueController.formatCoordinate(parsed))
        val point = c.generateWaypoint(parsed, 90.0, 1000.0, "东侧")
        assertEquals(31.21, point.lat, 0.00001)
        assertEquals(121.52, point.lon, 0.00001)
    }
    @Test fun `reverse route and guidance state`() {
        val c = OfflineRescueController(FakeNav())
        c.replaceRoute(listOf(RouteWaypointDto(0u, 1.0, 2.0, "起点", null, null, null), RouteWaypointDto(1u, 3.0, 4.0, "终点", null, null, null)))
        assertEquals(listOf("终点", "起点"), c.reverseRoute().map { it.name })
        assertEquals("已到达：终点", OfflineRescueController.guidanceMessage(c.guidance(CoordinateDto(3.0, 4.0)), c.route[0]))
        assertEquals("终点,起点", c.exportGpx())
    }
    @Test fun `invalid coordinates rejected`() {
        assertThrows(IllegalArgumentException::class.java) { OfflineRescueController.formatCoordinate(CoordinateDto(91.0, 0.0)) }
    }
}
