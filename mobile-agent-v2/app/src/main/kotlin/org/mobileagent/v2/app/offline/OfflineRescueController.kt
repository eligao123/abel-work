package org.mobileagent.v2.app.offline

import org.mobileagent.v2.marsnative.*
import java.util.Locale

/** JVM friendly navigation state and editing operations. Coordinates are checked before crossing JNI. */
class OfflineRescueController(private val engine: RescueNavFacade) : AutoCloseable {
    private val mutableRoute = mutableListOf<RouteWaypointDto>()
    val route: List<RouteWaypointDto> get() = mutableRoute.toList()

    fun parseCoordinate(text: String): CoordinateDto = engine.parseCoordinate(text).also(::validate)

    fun appendWaypoint(coordinate: CoordinateDto, name: String? = null, description: String? = null) {
        validate(coordinate)
        mutableRoute += RouteWaypointDto(mutableRoute.size.toUInt(), coordinate.lat, coordinate.lon, name?.trim()?.takeIf(String::isNotEmpty), "user", null, description)
    }

    fun generateWaypoint(origin: CoordinateDto, bearingDeg: Double, distanceM: Double, name: String? = null): RouteWaypointDto {
        validate(origin)
        require(bearingDeg.isFinite() && distanceM.isFinite() && distanceM in 0.0..1_000_000.0) { "方位或距离超出有效范围" }
        val point = engine.project(origin.lat, origin.lon, bearingDeg, distanceM).also(::validate)
        return RouteWaypointDto(mutableRoute.size.toUInt(), point.lat, point.lon, name, "projected", null, null).also(mutableRoute::add)
    }

    fun replaceRoute(points: List<RouteWaypointDto>) {
        require(points.size <= MAX_WAYPOINTS) { "航点数量过多" }
        points.forEach { validate(CoordinateDto(it.lat, it.lon)) }
        mutableRoute.clear()
        mutableRoute += points.mapIndexed { index, p -> p.copy(index = index.toUInt()) }
    }

    fun reverseRoute(): List<RouteWaypointDto> {
        val reversed = mutableRoute.asReversed().mapIndexed { index, point -> point.copy(index = index.toUInt()) }
        mutableRoute.clear(); mutableRoute += reversed
        return route
    }

    fun importGpx(xml: String) = replaceRoute(engine.parseGpx(xml))
    fun exportGpx(name: String = "Mars route"): String {
        require(mutableRoute.isNotEmpty()) { "请先添加航点" }
        return engine.buildGpx(name, route)
    }
    fun exportReverseGpx(name: String = "Mars return route"): String {
        require(mutableRoute.isNotEmpty()) { "请先添加航点" }
        return engine.buildGpx(name, route.asReversed().mapIndexed { i, p -> p.copy(index = i.toUInt()) })
    }

    fun guidance(position: CoordinateDto, targetIndex: Int = 0): RouteGuidanceDto {
        validate(position)
        require(mutableRoute.isNotEmpty()) { "请先导入或创建路书" }
        return engine.guidance(position.lat, position.lon, route, targetIndex.coerceIn(0, mutableRoute.lastIndex))
    }
    fun nearbyRescue(position: CoordinateDto, category: RescueCategoryDto = RescueCategoryDto.ALL, limit: Int = 5) =
        engine.nearestPois(position.also(::validate).lat, position.lon, category, limit.coerceIn(1, 20))

    override fun close() = engine.close()

    companion object {
        const val MAX_WAYPOINTS = 2_000
        fun formatCoordinate(point: CoordinateDto): String {
            validate(point)
            return String.format(Locale.ROOT, "%.6f, %.6f", point.lat, point.lon)
        }
        fun guidanceMessage(guidance: RouteGuidanceDto, waypoint: RouteWaypointDto): String = when {
            guidance.distanceToTargetM <= 15.0 -> "已到达：${waypoint.name?.takeIf(String::isNotBlank) ?: "航点 ${waypoint.index + 1u}"}"
            else -> "前往 ${waypoint.name?.takeIf(String::isNotBlank) ?: "航点 ${waypoint.index + 1u}"}：${formatDistance(guidance.distanceToTargetM)}，${guidance.directionZh}；全程剩余 ${formatDistance(guidance.remainingRouteM)}"
        }
        private fun formatDistance(meters: Double) = if (meters >= 1000) String.format(Locale.ROOT, "%.1f 公里", meters / 1000) else "${meters.toInt()} 米"
        private fun validate(point: CoordinateDto) {
            require(point.lat.isFinite() && point.lon.isFinite() && point.lat in -90.0..90.0 && point.lon in -180.0..180.0) { "经纬度超出有效范围" }
        }
    }
}
