package org.mobileagent.v2.app

import android.content.SharedPreferences
import java.lang.reflect.Proxy
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.terminal.WorkstationNotificationEvent
import org.mobileagent.v2.app.terminal.WorkstationNotificationRoute
import org.mobileagent.v2.app.terminal.WorkstationNotificationRouter
import org.mobileagent.v2.app.ui.input.DynamicIslandConfig
import org.mobileagent.v2.app.ui.input.MarsControlPrefsStore

class DynamicIslandNotificationTest {
    @Test
    fun `Mars alert preference defaults off and persists independently of One UI mirroring`() {
        val values = mutableMapOf<String, Any>()
        val loader = SharedPreferences::class.java.classLoader
        val editor = Proxy.newProxyInstance(loader, arrayOf(SharedPreferences.Editor::class.java)) { proxy, method, args ->
            when (method.name) {
                "putInt", "putBoolean" -> proxy.also { values[args[0] as String] = args[1] }
                "apply" -> null
                else -> error(method.name)
            }
        } as SharedPreferences.Editor
        val prefs = Proxy.newProxyInstance(loader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "getInt", "getBoolean" -> values[args[0]] ?: args[1]
                else -> error(method.name)
            }
        } as SharedPreferences

        assertFalse(DynamicIslandConfig().preferIslandForMarsAlerts)
        val existing = MarsControlPrefsStore.readIslandConfig(prefs)
        assertFalse(existing.preferIslandForMarsAlerts)
        MarsControlPrefsStore.writeIslandConfig(editor, existing.copy(preferIslandForMarsAlerts = true)).apply()
        assertEquals(true, values["dynamic_island_prefer_mars_alerts"])
        val enabled = MarsControlPrefsStore.readIslandConfig(prefs)
        assertTrue(enabled.preferIslandForMarsAlerts)
        assertFalse(enabled.notificationsEnabled)
        MarsControlPrefsStore.writeIslandConfig(editor, enabled.copy(preferIslandForMarsAlerts = false)).apply()
        assertFalse(MarsControlPrefsStore.readIslandConfig(prefs).preferIslandForMarsAlerts)
    }

    @Test
    fun `expanded notification dimensions default safely, persist, and clamp out-of-range values`() {
        val values = mutableMapOf<String, Any>()
        val loader = SharedPreferences::class.java.classLoader
        val editor = Proxy.newProxyInstance(loader, arrayOf(SharedPreferences.Editor::class.java)) { proxy, method, args ->
            when (method.name) {
                "putInt", "putBoolean" -> proxy.also { values[args[0] as String] = args[1] }
                "apply" -> null
                else -> error(method.name)
            }
        } as SharedPreferences.Editor
        val prefs = Proxy.newProxyInstance(loader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "getInt", "getBoolean" -> values[args[0]] ?: args[1]
                else -> error(method.name)
            }
        } as SharedPreferences

        val defaults = MarsControlPrefsStore.readIslandConfig(prefs)
        assertEquals(DynamicIslandConfig.DEFAULT_EXPANDED_WIDTH_DP, defaults.expandedWidthDp)
        assertEquals(DynamicIslandConfig.DEFAULT_EXPANDED_MAX_HEIGHT_DP, defaults.expandedMaxHeightDp)

        val custom = defaults.copy(
            widthDp = 186,
            heightDp = 32,
            expandedWidthDp = 296,
            expandedMaxHeightDp = 310,
        )
        MarsControlPrefsStore.writeIslandConfig(editor, custom).apply()
        assertEquals(296, values["dynamic_island_expanded_width_dp"])
        assertEquals(310, values["dynamic_island_expanded_max_height_dp"])
        val reloaded = MarsControlPrefsStore.readIslandConfig(prefs)
        assertEquals(186, reloaded.widthDp)
        assertEquals(32, reloaded.heightDp)
        assertEquals(296, reloaded.expandedWidthDp)
        assertEquals(310, reloaded.expandedMaxHeightDp)

        values["dynamic_island_expanded_width_dp"] = 999
        values["dynamic_island_expanded_max_height_dp"] = 10
        val clamped = MarsControlPrefsStore.readIslandConfig(prefs)
        assertEquals(DynamicIslandConfig.MAX_EXPANDED_WIDTH_DP, clamped.expandedWidthDp)
        assertEquals(DynamicIslandConfig.MIN_EXPANDED_MAX_HEIGHT_DP, clamped.expandedMaxHeightDp)
    }

    @Test
    fun `Mars queue replaces the same route, keeps distinct runs, and rolls back a failed mount`() {
        val queue = DynamicIslandNotificationQueue(maxSize = 2)
        val mirrored = DynamicIslandNotification("mirror", "other.app", "Other", "Other", "Body")
        val run1 = DynamicIslandNotification(
            key = "mars:workstation:L2_APPROVAL:run-1",
            packageName = "com.termux",
            appLabel = "Mars",
            title = "Mars 等待 L2 审批",
            body = "待审批",
            openMarsAlert = { true },
        )
        val run2 = run1.copy(key = "mars:workstation:L2_APPROVAL:run-2")
        assertTrue(queue.offerMarsAlert(run1) { queue.current == run1 })
        assertTrue(queue.enqueue(mirrored))
        assertTrue(queue.offerMarsAlert(run1) { queue.current == run1 })
        assertEquals(2, queue.size)
        assertFalse(queue.offerMarsAlert(run2) { false })
        assertEquals(run1, queue.current)
        assertEquals(2, queue.size)
        assertTrue(queue.offerMarsAlert(run2) { true })
        assertEquals(run2, queue.dismissCurrent())
        assertEquals(run1, queue.current)
        assertTrue(queue.removeMarsAlerts())
        assertNull(queue.current)
    }

    @Test
    fun `Mars card opens workstation navigation without exposing approval actions`() {
        var route: WorkstationNotificationRoute? = null
        val item = DynamicIslandNotification(
            key = "mars:workstation:L2_APPROVAL:run-9",
            packageName = "com.termux",
            appLabel = "Mars",
            title = "Mars 等待 L2 审批",
            body = "待审批",
            openMarsAlert = {
                route = WorkstationNotificationRouter.run {
                    val extras = routeExtras(WorkstationNotificationEvent.L2_APPROVAL, "run-9")
                    parseRoute(extras[EXTRA_TARGET_TAB], extras[EXTRA_WORKSTATION_EVENT], extras[EXTRA_WORKSTATION_RUN_ID])
                }
                true
            },
        )
        assertTrue(item.isMarsAlert)
        assertTrue(item.actions.isEmpty())
        assertNull(route)
        assertTrue(item.open())
        assertEquals(WorkstationNotificationRoute(true, WorkstationNotificationEvent.L2_APPROVAL, "run-9"), route)
        assertFalse(item.copy(openMarsAlert = { false }).open())
        assertFalse(item.copy(openMarsAlert = { error("activity unavailable") }).open())
    }

    @Test
    fun `Mars cards respect the sensitive-body preference while retaining their route title`() {
        val item = DynamicIslandNotification("mars:screen-risk", "com.termux", "Mars", "Mars 看屏结果", "页面要求输入密码")
        assertEquals(NotificationPrivacyFilter.REDACTED_BODY, NotificationPrivacyFilter.marsAlertBody(item, true))
        assertEquals(item.body, NotificationPrivacyFilter.marsAlertBody(item, false))
        val ordinary = item.copy(body = "页面无明显风险")
        assertEquals(ordinary.body, NotificationPrivacyFilter.marsAlertBody(ordinary, true))
    }

    @Test
    fun `privacy filter ignores own app and system noise while redacting OTP, bank, and lockscreen notifications`() {
        val own = DynamicIslandNotification(
            key = "0|com.termux|1",
            packageName = "com.termux",
            appLabel = "Mars",
            title = "控机暂停",
            body = "等待继续",
            timestampMs = 1_000L,
        )
        assertNull(NotificationPrivacyFilter.sanitize(own, "com.termux", hideSensitiveBody = true, deviceLocked = false))

        val systemNoise = own.copy(key = "0|android|1", packageName = "android", appLabel = "Android")
        assertNull(NotificationPrivacyFilter.sanitize(systemNoise, "com.termux", hideSensitiveBody = true, deviceLocked = false))

        val otp = DynamicIslandNotification(
            key = "0|com.samsung.android.messaging|2",
            packageName = "com.samsung.android.messaging",
            appLabel = "信息",
            title = "银行短信",
            body = "您的验证码为 482910，5分钟内有效",
            timestampMs = 2_000L,
            actions = listOf(DynamicIslandNotificationAction("复制验证码")),
        )
        val redacted = requireNotNull(
            NotificationPrivacyFilter.sanitize(otp, "com.termux", hideSensitiveBody = true, deviceLocked = false),
        )
        assertTrue(redacted.sensitive)
        assertEquals("信息", redacted.title)
        assertEquals(NotificationPrivacyFilter.REDACTED_BODY, redacted.body)
        assertTrue(redacted.actions.isEmpty(), "Sensitive redacted notification must strip quick actions")

        val normal = DynamicIslandNotification(
            key = "0|com.sankuai.meituan|3",
            packageName = "com.sankuai.meituan",
            appLabel = "美团",
            title = "骑手已接单",
            body = "预计18分钟送达",
            progressPercent = 45,
            timestampMs = 3_000L,
        )
        val visible = requireNotNull(
            NotificationPrivacyFilter.sanitize(normal, "com.termux", hideSensitiveBody = true, deviceLocked = false),
        )
        assertFalse(visible.sensitive)
        assertEquals("骑手已接单", visible.title)
        assertEquals("预计18分钟送达", visible.body)
        assertEquals(45, visible.progressPercent)

        // When device is locked, even normal notifications are redacted by default.
        val lockedRedacted = requireNotNull(
            NotificationPrivacyFilter.sanitize(normal, "com.termux", hideSensitiveBody = true, deviceLocked = true),
        )
        assertTrue(lockedRedacted.sensitive)
        assertEquals(NotificationPrivacyFilter.REDACTED_BODY, lockedRedacted.body)
    }

    @Test
    fun `notification queue updates live progress in-place, deduplicates bursts, caps size, and removes by key`() {
        val queue = DynamicIslandNotificationQueue(maxSize = 3)
        val delivery40 = DynamicIslandNotification(
            key = "k-meituan",
            packageName = "com.sankuai.meituan",
            appLabel = "美团",
            title = "骑手配送中",
            body = "距您 1.2km",
            progressPercent = 40,
            timestampMs = 1_000L,
        )
        assertTrue(queue.enqueue(delivery40))
        // Identical duplicate within 1.5s burst window is dropped.
        assertFalse(queue.enqueue(delivery40.copy(timestampMs = 1_400L)))
        assertEquals(1, queue.size)

        // Progress update with same key replaces in-place instead of duplicating.
        val delivery75 = delivery40.copy(body = "距您 400m", progressPercent = 75, timestampMs = 1_600L)
        assertTrue(queue.enqueue(delivery75))
        assertEquals(1, queue.size)
        assertEquals(75, queue.current?.progressPercent)

        // New notifications promote to front and cap queue at maxSize=3.
        assertTrue(queue.enqueue(delivery40.copy(key = "k-2", title = "通知2", timestampMs = 3_000L)))
        assertTrue(queue.enqueue(delivery40.copy(key = "k-3", title = "通知3", timestampMs = 4_000L)))
        assertTrue(queue.enqueue(delivery40.copy(key = "k-4", title = "通知4", timestampMs = 5_000L)))
        assertEquals(3, queue.size)
        assertEquals("k-4", queue.current?.key)

        assertTrue(queue.removeByKey("k-4"))
        assertEquals("k-3", queue.current?.key)
        assertNotNull(queue.dismissCurrent())
        assertEquals("k-2", queue.current?.key)
    }
}
