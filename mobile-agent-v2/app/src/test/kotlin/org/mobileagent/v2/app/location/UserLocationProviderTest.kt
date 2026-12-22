package org.mobileagent.v2.app.location

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.io.IOException

class UserLocationProviderTest {
    @Test
    fun cachesSuccessfulLookupForFifteenMinutesAndRefreshesAtExpiry() {
        var now = 20_000L
        var reads = 0
        var label = "天津市滨海新区"
        val provider = CachedUserLocationProvider({ true }, { reads++; label }, { now })

        assertEquals("天津市滨海新区", provider.getCachedOrCurrentLocationLabel())
        label = "上海市浦东新区"
        now += 15 * 60 * 1_000L - 1
        assertEquals("天津市滨海新区", provider.getCachedOrCurrentLocationLabel())
        assertEquals(1, reads)

        now++
        assertEquals("上海市浦东新区", provider.getCachedOrCurrentLocationLabel())
        assertEquals(2, reads)
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun deniesReadsAndClearsCacheWhenPermissionOrLocationIsDisabled(revokePermission: Boolean) {
        var granted = false
        var enabled = true
        var reads = 0
        val provider = CachedUserLocationProvider({ granted && enabled }, { reads++; "天津市滨海新区" }, { 0L })

        assertNull(provider.getCachedOrCurrentLocationLabel())
        assertEquals(0, reads)
        granted = true
        assertEquals("天津市滨海新区", provider.getCachedOrCurrentLocationLabel())
        if (revokePermission) granted = false else enabled = false
        assertNull(provider.getCachedOrCurrentLocationLabel())
        assertEquals(1, reads)

        granted = true
        enabled = true
        assertEquals("天津市滨海新区", provider.getCachedOrCurrentLocationLabel())
        assertEquals(2, reads)
    }

    @Test
    fun missingFixAndGeocoderFailureReturnNullWithoutCaching() {
        var reads = 0
        val provider = CachedUserLocationProvider({ true }, {
            when (reads++) {
                0 -> null
                1 -> throw IOException("geocoder unavailable")
                else -> "天津市滨海新区"
            }
        }, { 0L })

        assertNull(provider.getCachedOrCurrentLocationLabel())
        assertNull(provider.getCachedOrCurrentLocationLabel())
        assertEquals("天津市滨海新区", provider.getCachedOrCurrentLocationLabel())
        assertEquals(3, reads)
    }

    @Test
    fun permissionRevokedDuringLookupDiscardsResult() {
        var granted = true
        val provider = CachedUserLocationProvider({ granted }, {
            granted = false
            "天津市滨海新区"
        }, { 0L })

        assertNull(provider.getCachedOrCurrentLocationLabel())
    }

    @Test
    fun labelsUseChineseAdministrativeFieldsWithoutStreetOrNeighborhood() {
        assertEquals("天津市滨海新区", chineseLocationLabel("天津市", "天津", null, "滨海新区"))
        assertEquals("北京市海淀区", chineseLocationLabel("北京市", "海淀区", null, "海淀街道"))
        assertEquals("成都市郫县", chineseLocationLabel("四川省", "成都市", "郫县", "犀浦街道"))
        assertEquals("上海市浦东新区", chineseLocationLabel("上海市", "上海市", null, "上海市浦东新区"))
        assertEquals("深圳市", chineseLocationLabel("广东省", "深圳市", null, "深南大道1001号"))
        assertEquals("深圳市", chineseLocationLabel("广东省", "深圳市", null, "白石洲小区"))
        assertNull(chineseLocationLabel("广东省", null, null, "深南大道1001号"))
    }
}
