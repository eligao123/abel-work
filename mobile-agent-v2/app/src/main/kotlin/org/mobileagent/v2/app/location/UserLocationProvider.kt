package org.mobileagent.v2.app.location

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import java.util.Locale
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

fun interface UserLocationProvider {
    /** Returns a city or city and district label, or null if no location is available. */
    fun getCachedOrCurrentLocationLabel(): String?
}

private const val LOCATION_TTL_MS = 15 * 60 * 1_000L

internal class CachedUserLocationProvider(
    private val isLocationAllowed: () -> Boolean,
    private val readLocationLabel: () -> String?,
    private val elapsedRealtimeMs: () -> Long,
) : UserLocationProvider {
    private data class CachedLabel(val label: String, val refreshedAtMs: Long)

    private val lock = Any()
    private var cached: CachedLabel? = null

    override fun getCachedOrCurrentLocationLabel(): String? = synchronized(lock) {
        try {
            if (!isLocationAllowed()) {
                cached = null
                return null
            }
            val now = elapsedRealtimeMs()
            cached?.takeIf { now - it.refreshedAtMs in 0 until LOCATION_TTL_MS }?.let { return it.label }

            cached = null
            val label = readLocationLabel()?.trim()?.takeIf(String::isNotEmpty) ?: return null
            if (!isLocationAllowed()) return null
            cached = CachedLabel(label, elapsedRealtimeMs())
            label
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (_: Exception) {
            cached = null
            null
        }
    }
}

internal class AndroidUserLocationProvider(
    context: Context,
    elapsedRealtimeMs: () -> Long = SystemClock::elapsedRealtime,
) : UserLocationProvider {
    private val appContext = context.applicationContext
    private val locationManager by lazy { appContext.getSystemService(LocationManager::class.java) }
    private val cache = CachedUserLocationProvider(::isLocationAllowed, ::readLocationLabel, elapsedRealtimeMs)
    private val geocoderExecutor = ThreadPoolExecutor(
        0, 1, 30, TimeUnit.SECONDS, SynchronousQueue(),
        { runnable -> Thread(runnable, "mars-location-geocoder").apply { isDaemon = true } },
    )

    override fun getCachedOrCurrentLocationLabel(): String? {
        if (Looper.myLooper() == Looper.getMainLooper()) return null
        return cache.getCachedOrCurrentLocationLabel()
    }

    private fun isLocationAllowed(): Boolean =
        appContext.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED &&
            locationManager?.isLocationEnabled == true

    private fun lastKnownLocation(): Location? {
        val manager = locationManager ?: return null
        val locations = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER).mapNotNull { provider ->
            try {
                manager.getLastKnownLocation(provider)
            } catch (_: IllegalArgumentException) {
                null
            }
        }
        val now = SystemClock.elapsedRealtimeNanos()
        return locations.filter {
            it.elapsedRealtimeNanos > 0 && now - it.elapsedRealtimeNanos in 0 until TimeUnit.MILLISECONDS.toNanos(LOCATION_TTL_MS) &&
                it.latitude in -90.0..90.0 && it.longitude in -180.0..180.0
        }.maxByOrNull { it.elapsedRealtimeNanos }
    }

    private fun readLocationLabel(): String? {
        val location = lastKnownLocation() ?: return null
        // Use the worker for compatibility with Android versions before the Geocoder callback API.
        val query = geocoderExecutor.submit<String?> {
            if (!Geocoder.isPresent()) return@submit null
            @Suppress("DEPRECATION")
            val addresses = Geocoder(appContext, Locale.SIMPLIFIED_CHINESE)
                .getFromLocation(location.latitude, location.longitude, 1)
            val address = addresses?.firstOrNull() ?: return@submit null
            chineseLocationLabel(address.adminArea, address.locality, address.subAdminArea, address.subLocality)
        }
        return try {
            query.get(1_500, TimeUnit.MILLISECONDS)
        } finally {
            if (!query.isDone) query.cancel(true)
        }
    }
}

private val chinesePlaceName = Regex("""[\p{IsHan}·]{2,24}""")
private val municipalities = mapOf("北京" to "北京市", "上海" to "上海市", "天津" to "天津市", "重庆" to "重庆市")
private val nonDistrictSuffixes = listOf("小区", "社区", "校区", "景区", "园区", "自治区")

internal fun chineseLocationLabel(
    adminArea: String?, locality: String?, subAdminArea: String?, subLocality: String?,
): String? {
    val city = sequenceOf(locality, subAdminArea, adminArea).mapNotNull { it?.trim() }.firstNotNullOfOrNull { name ->
        municipalities[name] ?: name.takeIf { it.endsWith("市") && chinesePlaceName.matches(it) }
    } ?: return null
    val district = sequenceOf(subLocality, subAdminArea, locality)
        .mapNotNull { it?.trim()?.removePrefix(city) }
        .firstOrNull { name ->
            chinesePlaceName.matches(name) && (name.endsWith("区") || name.endsWith("县")) &&
                nonDistrictSuffixes.none(name::endsWith)
        }
    return city + district.orEmpty()
}
