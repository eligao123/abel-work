package org.mobileagent.v2.app.memory

import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.kernel.JdbcSqliteStore

class AgentLessonDistillerTest {
    @Test
    fun `deterministic distiller creates bounded sanitized lesson`() {
        val result = AgentLessonDistiller().distill(
            LessonObservation(
                scope = LessonScope.GUI,
                appPackage = "com.example.app",
                triggerText = "切换应用后页面出现短暂加载骨架",
                pitfallText = "立即点击会拿到不完整目标",
                resolutionText = "等待页面稳定后重新采集",
                source = LessonSource.AUTO_RECOVERY,
            ),
        )
        val accepted = result as LessonDistillResult.Accepted
        assertEquals("切换应用后页面出现短暂加载骨架", accepted.draft.triggerPattern)
        assertTrue(accepted.draft.resolutionAdvice.length <= AgentLessonStore.MAX_ADVICE_CHARS)
    }

    @Test
    fun `distiller excludes raw screen text sensitive data preferences and temporary facts`() {
        val distiller = AgentLessonDistiller()
        assertTrue(distiller.distill(observation(rawScreenText = "x".repeat(401))) is LessonDistillResult.Rejected)
        assertTrue(distiller.distill(observation(pitfall = "token=sk-123456789")) is LessonDistillResult.Rejected)
        assertTrue(distiller.distill(observation(pitfall = "我喜欢这种称呼")) is LessonDistillResult.Rejected)
        assertTrue(distiller.distill(observation(pitfall = "本次订单金额需要记住")) is LessonDistillResult.Rejected)
    }

    @Test
    fun `distiller writes asynchronously and respects executor`() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val store = AgentLessonStore(sqlite)
            val completed = AtomicBoolean(false)
            AgentLessonDistiller().distillAndWriteAsync(
                observation = observation(),
                store = store,
                executor = Executor { it.run() },
                onComplete = { completed.set(it is LessonDistillResult.Accepted) },
            )
            assertTrue(completed.get())
            assertEquals(1, store.list().size)
        }
    }

    private fun observation(
        pitfall: String = "页面尚未稳定时过早点击",
        rawScreenText: String? = null,
    ) = LessonObservation(
        scope = LessonScope.GUI,
        appPackage = "com.example.app",
        triggerText = "切换应用后页面加载",
        pitfallText = pitfall,
        resolutionText = "等待稳定后重新采集",
        source = LessonSource.AUTO_RECOVERY,
        rawScreenText = rawScreenText,
    )
}
