package org.mobileagent.v2.app.screen

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ScreenRiskPolicyTest {
    @Test
    fun `previous page exclusion includes own package and launchers without duplicates`() {
        val result = ScreenRiskPolicy.exclusionPackages(
            previousPage = true,
            ownPackage = "com.termux",
            launchers = setOf("com.sec.android.app.launcher", "com.termux", "com.android.launcher"),
        )
        assertEquals(setOf("com.termux", "com.sec.android.app.launcher", "com.android.launcher"), result)
    }

    @Test
    fun `previous page false yields empty exclusions`() {
        assertTrue(ScreenRiskPolicy.exclusionPackages(previousPage = false, ownPackage = "com.termux", launchers = setOf("launcher")).isEmpty())
    }

    @Test
    fun `previous page true with empty launcher set still excludes own package`() {
        assertEquals(setOf("com.termux"), ScreenRiskPolicy.exclusionPackages(previousPage = true, ownPackage = "com.termux", launchers = emptySet()))
    }

    @Test
    fun `result notification only posts for active excluded screen checks`() {
        val excluded = setOf("com.termux")
        assertTrue(ScreenRiskPolicy.shouldPostResultNotification(excluded, isCurrent = true))
        assertFalse(ScreenRiskPolicy.shouldPostResultNotification(excluded, isCurrent = false))
        assertFalse(ScreenRiskPolicy.shouldPostResultNotification(emptySet(), isCurrent = true))
        assertFalse(ScreenRiskPolicy.shouldPostResultNotification(emptySet(), isCurrent = false))
    }

    @Test
    fun `risk notification title reflects risk level`() {
        assertEquals("Abel 看屏风险预警", ScreenRiskPolicy.notificationTitle(highRisk = true))
        assertEquals("Abel 看屏结果", ScreenRiskPolicy.notificationTitle(highRisk = false))
    }

    @Test
    fun `notification route covers island system and none branches`() {
        assertEquals(ScreenRiskNotificationRoute.ISLAND, ScreenRiskPolicy.notificationRoute(highRisk = false, islandPosted = true, hasNotificationManager = true))
        assertEquals(ScreenRiskNotificationRoute.SYSTEM_NOTIFICATION, ScreenRiskPolicy.notificationRoute(highRisk = true, islandPosted = true, hasNotificationManager = true))
        assertEquals(ScreenRiskNotificationRoute.SYSTEM_NOTIFICATION, ScreenRiskPolicy.notificationRoute(highRisk = false, islandPosted = false, hasNotificationManager = true))
        assertEquals(ScreenRiskNotificationRoute.NONE, ScreenRiskPolicy.notificationRoute(highRisk = false, islandPosted = false, hasNotificationManager = false))
        assertEquals(ScreenRiskNotificationRoute.NONE, ScreenRiskPolicy.notificationRoute(highRisk = true, islandPosted = true, hasNotificationManager = false))
    }

    @Test
    fun `clean advice trims and clips to 120 characters`() {
        assertEquals("advice", ScreenRiskPolicy.cleanAdvice("  advice  "))
        assertEquals(120, ScreenRiskPolicy.cleanAdvice("x".repeat(200)).length)
        assertEquals(120, ScreenRiskPolicy.cleanAdvice("y".repeat(120)).length)
    }
}