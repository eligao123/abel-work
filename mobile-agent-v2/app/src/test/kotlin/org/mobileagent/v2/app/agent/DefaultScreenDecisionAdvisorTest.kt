package org.mobileagent.v2.app.agent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.agent.contracts.TransitionRisk
import org.mobileagent.v2.app.agent.contracts.WorldModelAdvice
import org.mobileagent.v2.kernel.DehydrationFirewall
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx

class DefaultScreenDecisionAdvisorTest {
    private val advisor = DefaultScreenDecisionAdvisor()

    @Test
    fun recommendsHabitAndAsksForConfirmation() {
        val proposal = checkNotNull(advisor.propose(routeChoices(), listOf("通常选公交")))

        assertEquals(2, proposal.recommendedIndex)
        assertEquals("按习惯选公交吗？", proposal.spokenQuestion)
        assertEquals(listOf("n1", "n2"), proposal.options.map { it.nodeId })
    }

    @Test
    fun asksBetweenTwoOptionsWhenHabitDoesNotMatch() {
        val proposal = checkNotNull(advisor.propose(routeChoices(), listOf("驾车")))

        assertNull(proposal.recommendedIndex)
        assertEquals(listOf("地铁", "公交"), proposal.options.map { it.label })
        assertEquals("地铁还是公交？", proposal.spokenQuestion)
    }

    @Test
    fun filtersNoiseAndKeepsAtMostFourOptionsWithStableIndices() {
        val payload = screen(
            button("heading", "选择出行方式").copy(semanticRole = "text", clickable = false),
            button("ad", "查看详情").copy(contentDescription = "广告"),
            button("addOn", "去凑单"),
            button("disabled", "轮渡").copy(enabled = false),
            button("unlabeled", "").copy(semanticRole = null),
            button("n1", "地铁"),
            button("n2", "公交"),
            button("n3", "骑行"),
            button("n4", "驾车"),
            button("n5", "").copy(
                contentDescription = "步行",
                className = "androidx.appcompat.widget.AppCompatImageButton",
                semanticRole = null,
            ),
        )
        val withoutHabit = checkNotNull(advisor.propose(payload, emptyList()))
        val withHabit = checkNotNull(advisor.propose(payload, listOf("步行")))

        assertEquals(listOf("n1", "n2", "n3", "n4"), withoutHabit.options.map { it.nodeId })
        assertEquals("选第几项？", withoutHabit.spokenQuestion)
        assertEquals(listOf(1, 2, 3, 4), withHabit.options.map { it.index })
        assertEquals(listOf("n1", "n2", "n3", "n5"), withHabit.options.map { it.nodeId })
        assertEquals(4, withHabit.recommendedIndex)
        assertEquals("按习惯选步行吗？", withHabit.spokenQuestion)
    }

    @Test
    fun returnsNullWhenFewerThanTwoActionsCanBeIdentified() {
        val payload = screen(button("n1", "继续"), button("n2", "去凑单"))

        assertNull(advisor.propose(payload, emptyList()))
    }

    @Test
    fun skipsDeterministicallyEvenWithARiskAndMatchingHabit() {
        val worldAdvice = advice(TransitionRisk.HIGH_RISK_GATE2).copy(isDeterministicSkip = true)

        assertNull(advisor.propose(routeChoices(), listOf("地铁"), worldAdvice))
    }

    @Test
    fun warnsAboutHighRiskAndStillConfirmsHabit() {
        val proposal = checkNotNull(
            advisor.propose(routeChoices(), listOf("地铁"), advice(TransitionRisk.HIGH_RISK_GATE2)),
        )

        assertEquals(1, proposal.recommendedIndex)
        assertEquals("操作有风险，按习惯选地铁吗？", proposal.spokenQuestion)
    }

    @Test
    fun offersARecoveryHintForUnexpectedPopups() {
        val proposal = checkNotNull(
            advisor.propose(routeChoices(), emptyList(), advice(TransitionRisk.UNEXPECTED_POPUP)),
        )

        assertEquals("有弹窗，可先返回。地铁还是公交？", proposal.spokenQuestion)
    }

    @Test
    fun countsTheRiskPrefixAndPunctuationInTheTwentyFiveCharacterLimit() {
        val risk = advice(TransitionRisk.HIGH_RISK_GATE2)
        val fittingLabel = "长".repeat(13)
        val oversizedLabel = fittingLabel + "长"
        val fitting = checkNotNull(
            advisor.propose(screen(button("n1", fittingLabel), button("n2", "取消")), listOf(fittingLabel), risk),
        )
        val oversized = checkNotNull(
            advisor.propose(screen(button("n1", oversizedLabel), button("n2", "取消")), listOf(oversizedLabel), risk),
        )

        assertEquals(25, fitting.spokenQuestion.length)
        assertEquals("操作有风险，按习惯选第1项吗？", oversized.spokenQuestion)
        assertTrue(oversized.spokenQuestion.length <= 25)
    }

    @Test
    fun keepsUrlsAndTechnicalErrorsOutOfSpeech() {
        val risk = advice(TransitionRisk.UNEXPECTED_POPUP).copy(shortHint = "SocketTimeoutException")
        for (label in listOf("打开 https://example.com", "请求失败", "SocketTimeoutException")) {
            val payload = screen(button("n1", label), button("n2", "取消"))
            val proposal = checkNotNull(advisor.propose(payload, listOf(label), risk))

            assertEquals(1, proposal.recommendedIndex)
            assertEquals("有弹窗，可先返回。按习惯选第1项吗？", proposal.spokenQuestion)
            assertTrue(proposal.spokenQuestion.length <= 25)
        }
    }

    private fun routeChoices(): String = screen(button("n1", "地铁"), button("n2", "公交"))

    private fun advice(risk: TransitionRisk) =
        WorldModelAdvice(isDeterministicSkip = false, surpriseScore = 0.8f, predictedRisk = risk)

    private fun button(id: String, label: String) = PrunedNode(
        nodeId = id,
        text = label,
        className = "android.widget.Button",
        bounds = RectPx(0, 0, 100, 40),
        clickable = true,
        semanticRole = "button",
    )

    private fun screen(vararg nodes: PrunedNode): String =
        DehydrationFirewall().dehydrate(
            ObservedSurface(
                captureId = "test",
                monotonicNanos = 1,
                mode = ExecutionMode.MODE_1_ACCESSIBILITY,
                packageName = "org.mobileagent.test",
                viewportWidthPx = 100,
                viewportHeightPx = 100,
                isSecureFlagSuspected = false,
                nodes = nodes.toList(),
                surfaceFingerprint = "test",
            ),
        ).payload
}
