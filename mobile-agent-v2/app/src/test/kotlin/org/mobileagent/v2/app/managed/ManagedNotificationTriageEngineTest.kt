package org.mobileagent.v2.app.managed

import java.security.MessageDigest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.DynamicIslandNotification

class ManagedNotificationTriageEngineTest {
    private fun notification(
        key: String = "key-1",
        packageName: String = "com.example.gallery",
        appLabel: String = "相册",
        title: String = "标题",
        body: String = "内容",
        sensitive: Boolean = false,
        timestampMs: Long = 0L,
    ) = DynamicIslandNotification(
        key = key,
        packageName = packageName,
        appLabel = appLabel,
        title = title,
        body = body,
        sensitive = sensitive,
        timestampMs = timestampMs,
    )

    private fun allLocalOnly() = ManagedNotificationCategory.entries.filter { it.localOnly }

    @Test
    fun `categories define local-only red lines and cloud eligibility`() {
        assertEquals(
            setOf(
                ManagedNotificationCategory.OTP_AUTHENTICATOR,
                ManagedNotificationCategory.FINANCIAL,
                ManagedNotificationCategory.HUMAN_CHECK,
                ManagedNotificationCategory.SECURE_REDACTED,
            ),
            allLocalOnly().toSet(),
        )
        val cloudEligible = ManagedNotificationCategory.entries.filterNot { it.localOnly }.toSet()
        assertEquals(
            setOf(
                ManagedNotificationCategory.MESSAGING,
                ManagedNotificationCategory.RIDE,
                ManagedNotificationCategory.REMINDER,
                ManagedNotificationCategory.DELIVERY,
                ManagedNotificationCategory.SYSTEM,
                ManagedNotificationCategory.OTHER,
            ),
            cloudEligible,
        )
        val priorities = ManagedNotificationCategory.entries.map { it.priority }
        assertEquals(priorities.sortedDescending(), priorities)
    }

    @Test
    fun `OTP notifications are local only and never produce a cloud payload`() {
        val engine = ManagedNotificationTriageEngine()
        val result = engine.triage(
            notification(
                key = "otp-secret-key-123",
                packageName = "com.example.sms",
                appLabel = "短信",
                title = "您的登录验证码",
                body = "验证码 482913，5 分钟内有效，请勿泄露",
            ),
        )
        assertEquals(ManagedNotificationCategory.OTP_AUTHENTICATOR, result.category)
        assertTrue(result.localOnly)
        assertFalse(result.cloudAllowed)
        assertTrue(result.requiresHumanApproval)
        assertNull(engine.cloudPayloadFor(result))
        assertFalse(result.summaryZh.contains("482913"))
        assertFalse(result.summaryZh.contains("您的登录验证码"))
        assertFalse(result.summaryZh.contains("请勿泄露"))
        assertTrue(result.summaryZh.contains("短信"))
        assertTrue(result.summaryZh.contains(ManagedNotificationCategory.OTP_AUTHENTICATOR.labelZh))
        assertTrue(result.summaryZh.contains("仅本机处理，内容不外发"))

        val authenticatorPackage = engine.triage(
            notification(
                key = "auth-app",
                packageName = "com.google.android.apps.authenticator2",
                appLabel = "Authenticator",
                title = "新的登录请求",
                body = "批准登录 88 12 34",
            ),
        )
        assertEquals(ManagedNotificationCategory.OTP_AUTHENTICATOR, authenticatorPackage.category)
        assertTrue(authenticatorPackage.localOnly)
        assertNull(engine.cloudPayloadFor(authenticatorPackage))
        assertFalse(authenticatorPackage.summaryZh.contains("88 12 34"))
    }

    @Test
    fun `financial notifications from payment packages and copy are local only`() {
        val engine = ManagedNotificationTriageEngine()
        val fromPackage = engine.triage(
            notification(
                key = "wechat-pay",
                packageName = "com.tencent.mm",
                appLabel = "微信",
                title = "收款到账",
                body = "到账 520.00 元",
            ),
        )
        assertEquals(ManagedNotificationCategory.FINANCIAL, fromPackage.category)
        assertTrue(fromPackage.localOnly)
        assertFalse(fromPackage.cloudAllowed)
        assertTrue(fromPackage.requiresHumanApproval)
        assertNull(engine.cloudPayloadFor(fromPackage))
        assertFalse(fromPackage.summaryZh.contains("520.00"))
        assertFalse(fromPackage.summaryZh.contains("收款到账"))

        val alipay = engine.triage(
            notification(
                key = "alipay",
                packageName = "com.eg.android.AlipayGphone",
                appLabel = "支付宝",
                title = "付款成功",
                body = "余额 1000.00 元",
            ),
        )
        assertEquals(ManagedNotificationCategory.FINANCIAL, alipay.category)
        assertNull(engine.cloudPayloadFor(alipay))

        val fromCopy = engine.triage(
            notification(
                key = "bank-copy",
                packageName = "com.example.notes",
                appLabel = "通知",
                title = "银行扣款提醒",
                body = "尾号 1234 借记卡扣款 88.00 元",
            ),
        )
        assertEquals(ManagedNotificationCategory.FINANCIAL, fromCopy.category)
        assertTrue(fromCopy.localOnly)
        assertNull(engine.cloudPayloadFor(fromCopy))
        assertFalse(fromCopy.summaryZh.contains("1234"))
        assertFalse(fromCopy.summaryZh.contains("88.00"))
    }

    @Test
    fun `human check and sensitive redacted notifications are local only`() {
        val engine = ManagedNotificationTriageEngine()
        val humanCheck = engine.triage(
            notification(
                key = "captcha",
                packageName = "com.example.browser",
                appLabel = "浏览器",
                title = "请完成滑块验证",
                body = "拖动滑块完成安全验证后继续",
            ),
        )
        assertEquals(ManagedNotificationCategory.HUMAN_CHECK, humanCheck.category)
        assertTrue(humanCheck.localOnly)
        assertNull(engine.cloudPayloadFor(humanCheck))
        assertFalse(humanCheck.summaryZh.contains("拖动滑块"))

        val sensitive = engine.triage(
            notification(
                key = "sensitive",
                packageName = "com.example.weather",
                appLabel = "天气",
                title = "今日提醒",
                body = "记得带伞",
                sensitive = true,
            ),
        )
        assertEquals(ManagedNotificationCategory.SECURE_REDACTED, sensitive.category)
        assertTrue(sensitive.localOnly)
        assertNull(engine.cloudPayloadFor(sensitive))
        assertFalse(sensitive.summaryZh.contains("记得带伞"))

        // Human-check copy outranks OTP copy when both appear.
        val both = engine.triage(
            notification(
                key = "both",
                packageName = "com.example.browser",
                title = "请输入验证码完成人机验证",
                body = "安全验证",
            ),
        )
        assertEquals(ManagedNotificationCategory.HUMAN_CHECK, both.category)
    }

    @Test
    fun `non-local categories produce cloud-safe payloads without raw title or body`() {
        val engine = ManagedNotificationTriageEngine()
        val messaging = engine.triage(
            notification(
                key = "msg",
                packageName = "com.example.chat",
                appLabel = "聊天",
                title = "小明",
                body = "小明发来一条消息：今晚吃什么呀",
            ),
        )
        assertEquals(ManagedNotificationCategory.MESSAGING, messaging.category)
        assertFalse(messaging.localOnly)
        assertTrue(messaging.cloudAllowed)
        assertTrue(messaging.requiresHumanApproval)
        val messagingPayload = engine.cloudPayloadFor(messaging)
        assertNotNull(messagingPayload)
        assertEquals(ManagedNotificationCategory.MESSAGING, messagingPayload!!.category)
        assertEquals("聊天", messagingPayload.appLabel)
        assertEquals(messaging.summaryZh, messagingPayload.summaryZh)
        assertFalse(messagingPayload.summaryZh.contains("今晚吃什么呀"))
        assertFalse(messagingPayload.summaryZh.contains("小明"))
        assertTrue(messagingPayload.summaryZh.contains("仅本机处理").not())

        data class Case(
            val expected: ManagedNotificationCategory,
            val packageName: String,
            val appLabel: String,
            val title: String,
            val body: String,
            val requiresHuman: Boolean,
        )
        val cases = listOf(
            Case(ManagedNotificationCategory.RIDE, "com.example.ride", "出行", "司机已接单", "车牌 1234", false),
            Case(ManagedNotificationCategory.REMINDER, "com.example.todo", "日程", "会议提醒", "下午三点开会", false),
            Case(ManagedNotificationCategory.DELIVERY, "com.example.delivery", "物流", "快递派件", "包裹已到驿站", false),
            Case(ManagedNotificationCategory.SYSTEM, "com.example.gallery", "系统", "系统更新完成", "点击查看", false),
            Case(ManagedNotificationCategory.SYSTEM, "com.android.systemui", "系统界面", "设备状态", "已连接", false),
            Case(ManagedNotificationCategory.OTHER, "com.example.gallery", "相册", "已保存", "保存到相册", false),
            Case(ManagedNotificationCategory.MESSAGING, "com.example.sms", "短信", "新消息", "明天见", true),
        )
        for (case in cases) {
            val result = engine.triage(
                notification(
                    key = "case-${case.expected.name}-${case.packageName}",
                    packageName = case.packageName,
                    appLabel = case.appLabel,
                    title = case.title,
                    body = case.body,
                ),
            )
            assertEquals(case.expected, result.category, case.title)
            assertFalse(result.localOnly, case.title)
            assertTrue(result.cloudAllowed, case.title)
            assertEquals(case.requiresHuman, result.requiresHumanApproval, case.title)
            val payload = engine.cloudPayloadFor(result)
            assertNotNull(payload, case.title)
            assertFalse(payload!!.summaryZh.contains(case.body), case.title)
            assertFalse(payload.summaryZh.contains(case.title), case.title)
            assertTrue(payload.summaryZh.contains(case.appLabel), case.title)
        }
    }

    @Test
    fun `cloud payload refuses local results and respects derived flags`() {
        val engine = ManagedNotificationTriageEngine()
        val result = engine.triage(
            notification(packageName = "com.example.chat", title = "新消息", body = "你好"),
        )
        assertNotNull(engine.cloudPayloadFor(result))
        assertNull(engine.cloudPayloadFor(result.copy(localOnly = true)))
        assertNull(engine.cloudPayloadFor(result.copy(cloudAllowed = false)))
    }

    @Test
    fun `summary uses fixed templates sanitizes app label and never embeds raw copy or keys`() {
        var clock = 7_777L
        val engine = ManagedNotificationTriageEngine(nowMs = { clock })
        val rawLabel = "\u0007  这是一个非常非常非常长的应用名称  \u0000"
        val rawTitle = "私密标题内容"
        val rawBody = "私密正文内容 998877"
        val result = engine.triage(
            notification(
                key = "raw-key-should-not-leak",
                packageName = "com.example.gallery",
                appLabel = rawLabel,
                title = rawTitle,
                body = rawBody,
                timestampMs = 0L,
            ),
        )
        assertEquals(clock, result.timestampMs)
        assertTrue(result.appLabel.length <= 16)
        assertFalse(result.appLabel.any { it.isISOControl() })
        assertFalse(result.summaryZh.contains(rawTitle))
        assertFalse(result.summaryZh.contains(rawBody))
        assertFalse(result.summaryZh.contains("998877"))
        assertFalse(result.summaryZh.contains("raw-key-should-not-leak"))
        assertFalse(result.notificationKeyHash.contains("raw-key-should-not-leak"))

        val blankLabel = engine.triage(
            notification(key = "blank", appLabel = "\u0007 \n", title = "标题", body = "内容"),
        )
        assertEquals("应用", blankLabel.appLabel)

        val explicitTimestamp = engine.triage(
            notification(key = "ts", timestampMs = 123_456L),
        )
        assertEquals(123_456L, explicitTimestamp.timestampMs)

        assertEquals("相册 · 其他通知", engine.triage(notification(key = "template")).summaryZh)
    }

    @Test
    fun `notification key is hashed with SHA-256 prefix deterministically`() {
        val engine = ManagedNotificationTriageEngine()
        val key = "com.example.chat|chat-42|123"
        val expected = MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray(Charsets.UTF_8))
            .take(8)
            .joinToString("") { byte ->
                (byte.toInt() and 0xFF).toString(16).padStart(2, '0')
            }
        val first = engine.triage(notification(key = key, packageName = "com.example.chat", title = "新消息", body = "你好"))
        val repeated = engine.triage(notification(key = key, packageName = "com.example.chat", title = "新消息", body = "你好"))
        val different = engine.triage(notification(key = "$key-other", packageName = "com.example.chat", title = "新消息", body = "你好"))

        assertEquals(expected, first.notificationKeyHash)
        assertEquals(16, first.notificationKeyHash.length)
        assertTrue(first.notificationKeyHash.matches(Regex("[0-9a-f]{16}")))
        assertEquals(first.notificationKeyHash, repeated.notificationKeyHash)
        assertNotEquals(first.notificationKeyHash, different.notificationKeyHash)
    }

    @Test
    fun `recent results are bounded newest first and clearable`() {
        val engine = ManagedNotificationTriageEngine(nowMs = { 1_000L }, maxRetained = 3)
        for (index in 1..5) {
            engine.triage(
                notification(
                    key = "k$index",
                    packageName = "com.example.gallery",
                    title = "标题$index",
                    body = "内容$index",
                    timestampMs = index.toLong(),
                ),
            )
        }
        val recent = engine.recent()
        assertEquals(listOf(5L, 4L, 3L), recent.map { it.timestampMs })
        assertEquals(listOf(5L, 4L), engine.recent(limit = 2).map { it.timestampMs })
        assertEquals(emptyList<ManagedTriageResult>(), engine.recent(limit = 0))
        assertEquals(3, engine.recent(limit = 99).size)
        assertEquals(emptyList<ManagedTriageResult>(), engine.recent(limit = -1))

        engine.clear()
        assertEquals(emptyList<ManagedTriageResult>(), engine.recent())

        assertEquals(40, ManagedNotificationTriageEngine.DEFAULT_MAX_RETAINED)
        assertThrows(IllegalArgumentException::class.java) {
            ManagedNotificationTriageEngine(maxRetained = 0)
        }
    }

    @Test
    fun `every retained triage result keeps local-only categories from yielding cloud payloads`() {
        val engine = ManagedNotificationTriageEngine()
        engine.triage(notification(key = "otp", packageName = "com.example.sms", title = "验证码 111222", body = "验证码 111222"))
        engine.triage(notification(key = "fin", packageName = "com.tencent.mm", title = "收款", body = "100 元"))
        engine.triage(notification(key = "chat", packageName = "com.example.chat", title = "新消息", body = "在吗"))
        val recent = engine.recent()
        assertEquals(3, recent.size)
        val local = recent.filter { it.localOnly }
        assertEquals(2, local.size)
        assertTrue(local.all { it.category in allLocalOnly() })
        assertTrue(local.all { engine.cloudPayloadFor(it) == null })
    }

    // ---- ManagedPhoneNotificationBus ----

    @BeforeEach
    fun resetBusBefore() {
        ManagedPhoneNotificationBus.resetForTest()
    }

    @AfterEach
    fun resetBusAfter() {
        ManagedPhoneNotificationBus.resetForTest()
    }

    @Test
    fun `bus is a pure no-op while inactive or without listeners`() {
        assertFalse(ManagedPhoneNotificationBus.isActive())
        assertFalse(ManagedPhoneNotificationBus.dispatch(notification()))
        assertEquals(0, ManagedPhoneNotificationBus.listenerCount())

        ManagedPhoneNotificationBus.setActive(true)
        assertTrue(ManagedPhoneNotificationBus.isActive())
        assertFalse(ManagedPhoneNotificationBus.dispatch(notification()))
        assertEquals(0, ManagedPhoneNotificationBus.listenerCount())
    }

    @Test
    fun `bus dispatches sanitized notifications to local listeners and isolates failures`() {
        val received = mutableListOf<DynamicIslandNotification>()
        val listener: (DynamicIslandNotification) -> Unit = { received += it }
        ManagedPhoneNotificationBus.addListener(listener)
        assertEquals(1, ManagedPhoneNotificationBus.listenerCount())

        val n = notification(key = "bus", title = "标题", body = "内容")
        assertFalse(ManagedPhoneNotificationBus.dispatch(n))
        assertTrue(received.isEmpty())

        ManagedPhoneNotificationBus.setActive(true)
        assertTrue(ManagedPhoneNotificationBus.dispatch(n))
        assertEquals(listOf(n), received)

        val exploding: (DynamicIslandNotification) -> Unit = { error("boom") }
        val second = mutableListOf<DynamicIslandNotification>()
        val secondListener: (DynamicIslandNotification) -> Unit = { second += it }
        ManagedPhoneNotificationBus.addListener(exploding)
        ManagedPhoneNotificationBus.addListener(secondListener)
        assertEquals(3, ManagedPhoneNotificationBus.listenerCount())

        val n2 = notification(key = "bus-2")
        assertTrue(ManagedPhoneNotificationBus.dispatch(n2))
        assertEquals(listOf(n, n2), received)
        assertEquals(listOf(n2), second)

        ManagedPhoneNotificationBus.removeListener(exploding)
        ManagedPhoneNotificationBus.removeListener(listener)
        assertEquals(1, ManagedPhoneNotificationBus.listenerCount())
        assertTrue(ManagedPhoneNotificationBus.dispatch(n2))
        assertEquals(listOf(n2, n2), second)

        ManagedPhoneNotificationBus.setActive(false)
        assertFalse(ManagedPhoneNotificationBus.dispatch(notification(key = "off")))
        assertEquals(listOf(n2, n2), second)

        ManagedPhoneNotificationBus.resetForTest()
        assertFalse(ManagedPhoneNotificationBus.isActive())
        assertEquals(0, ManagedPhoneNotificationBus.listenerCount())
    }

    @Test
    fun `bus returns false when every listener throws`() {
        ManagedPhoneNotificationBus.addListener { error("boom") }
        ManagedPhoneNotificationBus.setActive(true)
        assertFalse(ManagedPhoneNotificationBus.dispatch(notification()))
        assertEquals(1, ManagedPhoneNotificationBus.listenerCount())
    }
}