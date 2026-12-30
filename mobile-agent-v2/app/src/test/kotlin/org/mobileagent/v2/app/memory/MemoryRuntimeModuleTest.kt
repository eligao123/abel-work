package org.mobileagent.v2.app.memory

import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.CloudSlowBrainProtocol
import org.mobileagent.v2.app.EffortAwareSlowBrainBackend
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.ReasoningEffort
import org.mobileagent.v2.app.cloud.PromptPrefixCacheGovernor
import org.mobileagent.v2.app.chat.ChatMessageKind
import org.mobileagent.v2.app.skill.SqliteSkillRegistryStore
import org.mobileagent.v2.kernel.JdbcSqliteStore
import org.mobileagent.v2.spi.BrainResponse
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.SlowBrainBackend

class MemoryRuntimeModuleTest {
    private fun surface(packageName: String = "com.example.app") = ObservedSurface(
        captureId = "capture-1",
        monotonicNanos = 1L,
        mode = ExecutionMode.MODE_1_ACCESSIBILITY,
        packageName = packageName,
        viewportWidthPx = 100,
        viewportHeightPx = 200,
        isSecureFlagSuspected = false,
        surfaceFingerprint = "fp-1",
    )

    private fun module(
        sqlite: JdbcSqliteStore,
        recallVariantMemory: (String, Int, Int) -> String = { _, _, _ -> "" },
        activeHostIdProvider: () -> String? = { null },
        activeModelIdProvider: () -> String? = { null },
    ) = MemoryRuntimeModule(
        store = sqlite,
        skillRegistryProvider = { SqliteSkillRegistryStore(sqlite) },
        recallVariantMemory = recallVariantMemory,
        distillExecutor = { Executor { it.run() } },
        emergencyStopBus = EmergencyStopBus(),
        activeHostIdProvider = activeHostIdProvider,
        activeModelIdProvider = activeModelIdProvider,
    )

    @Test
    fun `lesson backend is exact pass through when recall has no hit`() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val module = module(sqlite)
            assertTrue(module.lessonRecallContext(LessonScope.CHAT, queryText = "无命中").isBlank())
            val captured = AtomicReference<String>()
            val backend = object : SlowBrainBackend {
                override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                    captured.set(prompt)
                    throw IllegalStateException("stop-after-capture")
                }
            }
            val wrapped = module.lessonAwareBackend(backend, LessonScope.CHAT, queryHint = "query")
            assertThrows(IllegalStateException::class.java) {
                wrapped.invoke(surface(), "original prompt", 123L)
            }
            assertEquals("original prompt", captured.get())
            assertTrue(module.agentLessonStore.list().isEmpty())
        }
    }

    @Test
    fun `lesson backend enriches prompt on recall hit and records hits`() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val module = module(sqlite)
            val written = module.agentLessonStore.write(AgentLessonDraft(
                scope = LessonScope.GUI,
                appPackage = "com.example.app",
                triggerPattern = "登录后页面卡住",
                pitfallSummary = "页面还未稳定",
                resolutionAdvice = "等待页面稳定后再操作",
                source = LessonSource.AUTO_RECOVERY,
            ))
            assertTrue(written is LessonWriteResult.Accepted)
            val captured = AtomicReference<String>()
            val backend = object : SlowBrainBackend {
                override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                    captured.set(prompt)
                    throw IllegalStateException("stop-after-capture")
                }
            }
            val wrapped = module.lessonAwareBackend(
                backend,
                scope = LessonScope.GUI,
                queryHint = "登录后页面卡住",
                limit = 4,
                charBudget = 1_000,
            )
            assertThrows(IllegalStateException::class.java) {
                wrapped.invoke(surface("com.example.app"), "登录后页面卡住 继续操作", 456L)
            }
            val prompt = captured.get()
            assertTrue(prompt.contains("LESSON_MEMORY"))
            assertTrue(prompt.contains("等待页面稳定后再操作"))
            assertTrue(prompt.endsWith("\n\n登录后页面卡住 继续操作"))
            assertEquals(1, module.agentLessonStore.list().single().hitCount)
        }
    }

    @Test
    fun `lesson backend delegates reasoning effort and keeps Mode 1 stable prefix intact`() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val module = module(sqlite)
            val written = module.agentLessonStore.write(AgentLessonDraft(
                scope = LessonScope.GUI,
                appPackage = "com.sankuai.meituan",
                triggerPattern = "美式咖啡",
                pitfallSummary = "页面还未稳定",
                resolutionAdvice = "先重新采集稳定页面，再继续下一步",
                source = LessonSource.AUTO_RECOVERY,
            ))
            assertTrue(written is LessonWriteResult.Accepted)

            val routedEfforts = mutableListOf<ReasoningEffort>()
            val capturedPrompt = AtomicReference<String>()
            fun fakeBackend(effort: ReasoningEffort): EffortAwareSlowBrainBackend = object : EffortAwareSlowBrainBackend {
                override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                    capturedPrompt.set(prompt)
                    throw IllegalStateException("stop-after-capture")
                }

                override fun withReasoningEffort(nextEffort: ReasoningEffort): SlowBrainBackend {
                    routedEfforts += nextEffort
                    return fakeBackend(nextEffort)
                }
            }

            val wrapped = module.lessonAwareBackend(
                fakeBackend(ReasoningEffort.HIGH),
                scope = LessonScope.GUI,
                queryHint = "在美团外卖选一杯普通美式咖啡",
            )
            assertTrue(wrapped is EffortAwareSlowBrainBackend)
            val routed = (wrapped as EffortAwareSlowBrainBackend).withReasoningEffort(ReasoningEffort.LOW)
            assertEquals(listOf(ReasoningEffort.LOW), routedEfforts)
            assertTrue(routed is EffortAwareSlowBrainBackend)

            val rawPrompt = """
                FAST_BRAIN_CAPABILITIES tap,swipe
                DEVICE_ENV locale=zh-CN region=CN tz=Asia/Shanghai currency=CNY play_store=false oem=samsung
                INSTALLED_APPS
                美团
                TASK_GOAL
                在美团外卖选一杯普通美式咖啡
                TASK_PLAN
                [>] 搜索并比价
                RECENT_ACTION_HISTORY
                (none)
                SURFACE_META package=com.sankuai.meituan viewport=1080x2340
                <SURFACE_DATA_abc123>{"cards":[{"title":"不要匹配屏幕文本"}]}</SURFACE_DATA_abc123>
            """.trimIndent()

            assertThrows(IllegalStateException::class.java) {
                routed.invoke(surface("com.sankuai.meituan"), rawPrompt, 456L)
            }
            val enriched = capturedPrompt.get()
            assertTrue(enriched.startsWith("FAST_BRAIN_CAPABILITIES tap,swipe\nDEVICE_ENV "))
            assertTrue(enriched.contains("LESSON_MEMORY"))
            assertEquals(
                CloudSlowBrainProtocol.stepSystemPrompt(rawPrompt),
                CloudSlowBrainProtocol.stepSystemPrompt(enriched),
            )
            val governor = PromptPrefixCacheGovernor("sess-m828", "gpt-6.2-sol")
            assertEquals(
                governor.splitMode1Prompt(rawPrompt).stablePrefix,
                governor.splitMode1Prompt(enriched).stablePrefix,
            )
            assertTrue(governor.splitMode1Prompt(enriched).dynamicTail.contains("LESSON_MEMORY"))
            assertFalse(governor.splitMode1Prompt(enriched).stablePrefix.contains("LESSON_MEMORY"))
        }
    }

    @Test
    fun `merged variant lesson memory isolates namespaces and skips the default namespace`() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            var recalls = 0
            var namespaceSeen: String? = null
            val module = module(sqlite, recallVariantMemory = { namespace, limit, budget ->
                recalls += 1
                namespaceSeen = namespace
                assertEquals(8, limit)
                assertEquals(900, budget)
                "偏好冰美式"
            })
            assertEquals("[ns_work]\n偏好冰美式", module.mergedVariantLessonMemory("帮我推荐饮品", "ns_work"))
            assertEquals(1, recalls)
            assertEquals("ns_work", namespaceSeen)

            assertNull(module.mergedVariantLessonMemory("随便聊聊", "ns_general"))
            assertEquals(1, recalls, "default namespace must not probe variant memory")
            assertNull(module.mergedVariantLessonMemory("随便聊聊", null))
            assertEquals(1, recalls)
        }
    }

    @Test
    fun memory_recall_inherits_host_profile_and_isolates_model_adaptation() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val module = module(sqlite)
            fun write(host: String, model: String, ownership: LessonOwnership, advice: String) {
                val result = module.agentLessonStore.write(AgentLessonDraft(
                    scope = LessonScope.CHAT,
                    appPackage = "",
                    triggerPattern = "电脑任务执行失败",
                    pitfallSummary = "电脑任务失败后的处理",
                    resolutionAdvice = advice,
                    source = LessonSource.MANUAL,
                    hostId = host,
                    modelId = model,
                    ownership = ownership,
                ))
                assertTrue(result is LessonWriteResult.Accepted, advice)
            }
            write("default", "default", LessonOwnership.GENERAL, "通用建议：先收集日志")
            write("host-A", "model-old", LessonOwnership.HOST_ENV, "主机专属建议：主机A使用专用目录")
            write("host-A", "model-old", LessonOwnership.MODEL_ADAPT, "旧模型适配建议：先执行旧流程")
            write("host-B", "model-new", LessonOwnership.HOST_ENV, "主机B专属建议：主机B独立配置")

            val newModel = module.lessonRecallContext(
                LessonScope.CHAT,
                appPackage = "",
                queryText = "电脑任务执行失败",
                limit = 20,
                charBudget = 4_000,
                hostId = "host-A",
                modelId = "model-new",
            )
            assertTrue(newModel.contains("通用建议"))
            assertTrue(newModel.contains("主机专属建议"))
            assertFalse(newModel.contains("旧模型适配建议"))
            assertFalse(newModel.contains("主机B专属建议"))

            val oldModel = module.lessonRecallContext(
                LessonScope.CHAT,
                appPackage = "",
                queryText = "电脑任务执行失败",
                limit = 20,
                charBudget = 4_000,
                hostId = "host-A",
                modelId = "model-old",
            )
            assertTrue(oldModel.contains("主机专属建议"))
            assertTrue(oldModel.contains("旧模型适配建议"))
            assertFalse(oldModel.contains("主机B专属建议"))

            write("host-A", "model-new", LessonOwnership.MODEL_ADAPT, "新模型适配建议：启用新版流程")
            val newModelAdapt = module.lessonRecallContext(
                LessonScope.CHAT,
                appPackage = "",
                queryText = "电脑任务执行失败",
                limit = 20,
                charBudget = 4_000,
                hostId = "host-A",
                modelId = "model-new",
            )
            assertTrue(newModelAdapt.contains("新模型适配建议"))
            assertTrue(newModelAdapt.contains("主机专属建议"))
            assertFalse(newModelAdapt.contains("旧模型适配建议"))
            assertFalse(newModelAdapt.contains("主机B专属建议"))

            val otherHost = module.lessonRecallContext(
                LessonScope.CHAT,
                appPackage = "",
                queryText = "电脑任务执行失败",
                limit = 20,
                charBudget = 4_000,
                hostId = "host-B",
                modelId = "model-new",
            )
            assertTrue(otherHost.contains("通用建议"))
            assertTrue(otherHost.contains("主机B专属建议"))
            assertFalse(otherHost.contains("主机专属建议"))
            assertFalse(otherHost.contains("新模型适配建议"))

            val unfiltered = module.lessonRecallContext(
                LessonScope.CHAT,
                appPackage = "",
                queryText = "电脑任务执行失败",
                limit = 20,
                charBudget = 4_000,
            )
            assertTrue(unfiltered.contains("通用建议"))
            assertTrue(unfiltered.contains("主机B专属建议"))
            assertTrue(unfiltered.contains("旧模型适配建议"))
        }
    }

    @Test
    fun module_providers_dynamically_scope_recall_and_protect_general_writes() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            var activeHost: String? = "host-A"
            var activeModel: String? = "model-1"
            val module = module(
                sqlite,
                activeHostIdProvider = { activeHost },
                activeModelIdProvider = { activeModel },
            )
            fun write(hostId: String, modelId: String, ownership: LessonOwnership, advice: String) {
                val result = module.agentLessonStore.write(AgentLessonDraft(
                    scope = LessonScope.CHAT,
                    appPackage = "com.example.app",
                    triggerPattern = "动态维度召回触发",
                    pitfallSummary = "动态维度召回问题",
                    resolutionAdvice = advice,
                    source = LessonSource.MANUAL,
                    hostId = hostId,
                    modelId = modelId,
                    ownership = ownership,
                ))
                assertTrue(result is LessonWriteResult.Accepted, advice)
            }
            write(AgentLessonStore.DEFAULT_HOST_ID, AgentLessonStore.DEFAULT_MODEL_ID, LessonOwnership.GENERAL, "通用建议")
            write("host-A", AgentLessonStore.DEFAULT_MODEL_ID, LessonOwnership.HOST_ENV, "主机A环境建议")
            write("host-B", AgentLessonStore.DEFAULT_MODEL_ID, LessonOwnership.HOST_ENV, "主机B环境建议")
            write("host-A", "model-1", LessonOwnership.MODEL_ADAPT, "主机A模型1建议")
            write("host-A", "model-2", LessonOwnership.MODEL_ADAPT, "主机A模型2建议")
            write("host-B", "model-2", LessonOwnership.MODEL_ADAPT, "主机B模型2建议")

            fun recallViaProviders(): String = module.lessonRecallContext(
                LessonScope.CHAT,
                appPackage = "com.example.app",
                queryText = "动态维度召回触发",
                limit = 20,
                charBudget = 4_000,
            )
            val hostAModel1 = recallViaProviders()
            assertTrue(hostAModel1.contains("通用建议"))
            assertTrue(hostAModel1.contains("主机A环境建议"))
            assertTrue(hostAModel1.contains("主机A模型1建议"))
            assertFalse(hostAModel1.contains("主机B环境建议"))
            assertFalse(hostAModel1.contains("主机A模型2建议"))
            assertFalse(hostAModel1.contains("主机B模型2建议"))

            val captured = AtomicReference<String>()
            val backend = object : SlowBrainBackend {
                override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                    captured.set(prompt)
                    throw IllegalStateException("stop-after-capture")
                }
            }
            val wrapped = module.lessonAwareBackend(
                backend,
                scope = LessonScope.CHAT,
                queryHint = "动态维度召回触发",
                limit = 20,
                charBudget = 4_000,
            )

            activeHost = "host-B"
            activeModel = "model-2"
            val hostBModel2 = recallViaProviders()
            assertTrue(hostBModel2.contains("通用建议"))
            assertTrue(hostBModel2.contains("主机B环境建议"))
            assertTrue(hostBModel2.contains("主机B模型2建议"))
            assertFalse(hostBModel2.contains("主机A环境建议"))
            assertFalse(hostBModel2.contains("主机A模型1建议"))
            assertFalse(hostBModel2.contains("主机A模型2建议"))

            assertThrows(IllegalStateException::class.java) {
                wrapped.invoke(surface(), "动态维度召回问题 继续排查", 123L)
            }
            val promptHostB = captured.get()
            assertTrue(promptHostB.contains("通用建议"))
            assertTrue(promptHostB.contains("主机B环境建议"))
            assertTrue(promptHostB.contains("主机B模型2建议"))
            assertFalse(promptHostB.contains("主机A环境建议"))
            assertFalse(promptHostB.contains("主机A模型1建议"))
            assertFalse(promptHostB.contains("主机A模型2建议"))

            activeHost = "host-A"
            activeModel = "model-1"
            assertThrows(IllegalStateException::class.java) {
                wrapped.invoke(surface(), "动态维度召回问题 继续排查", 124L)
            }
            val promptHostA = captured.get()
            assertTrue(promptHostA.contains("通用建议"))
            assertTrue(promptHostA.contains("主机A环境建议"))
            assertTrue(promptHostA.contains("主机A模型1建议"))
            assertFalse(promptHostA.contains("主机B环境建议"))
            assertFalse(promptHostA.contains("主机A模型2建议"))
            assertFalse(promptHostA.contains("主机B模型2建议"))

            module.distillLessonAsync(
                LessonObservation(
                    scope = LessonScope.CHAT,
                    appPackage = "com.example.app",
                    triggerText = "通用写入保护触发",
                    pitfallText = "通用经验不能绑定活跃维度",
                    resolutionText = "保持默认维度以便全局召回",
                    source = LessonSource.MANUAL,
                    ownership = LessonOwnership.GENERAL,
                ),
            )
            val general = module.agentLessonStore.list(LessonScope.CHAT, "com.example.app")
                .single { it.triggerPattern == "通用写入保护触发" }
            assertEquals(AgentLessonStore.DEFAULT_HOST_ID, general.hostId)
            assertEquals(AgentLessonStore.DEFAULT_MODEL_ID, general.modelId)
            assertEquals(LessonOwnership.GENERAL, general.ownership)

            module.distillLessonAsync(
                LessonObservation(
                    scope = LessonScope.CHAT,
                    appPackage = "com.example.app",
                    triggerText = "主机环境自动维度触发",
                    pitfallText = "主机环境经验应带入活跃主机",
                    resolutionText = "写入当前活跃主机和模型维度",
                    source = LessonSource.MANUAL,
                    ownership = LessonOwnership.HOST_ENV,
                ),
            )
            val hostEnv = module.agentLessonStore.list(LessonScope.CHAT, "com.example.app")
                .single { it.triggerPattern == "主机环境自动维度触发" }
            assertEquals("host-A", hostEnv.hostId)
            assertEquals("model-1", hostEnv.modelId)

            activeHost = "host-C"
            activeModel = "model-2"
            module.distillLessonAsync(
                LessonObservation(
                    scope = LessonScope.CHAT,
                    appPackage = "com.example.app",
                    triggerText = "模型适配自动维度触发",
                    pitfallText = "模型适配经验应带入新模型维度",
                    resolutionText = "写入新的活跃主机和模型维度",
                    source = LessonSource.MANUAL,
                    ownership = LessonOwnership.MODEL_ADAPT,
                ),
            )
            val modelAdapt = module.agentLessonStore.list(LessonScope.CHAT, "com.example.app")
                .single { it.triggerPattern == "模型适配自动维度触发" }
            assertEquals("host-C", modelAdapt.hostId)
            assertEquals("model-2", modelAdapt.modelId)

            module.distillLessonAsync(
                LessonObservation(
                    scope = LessonScope.CHAT,
                    appPackage = "com.example.app",
                    triggerText = "显式参数优先维度触发",
                    pitfallText = "显式参数应优先于观察值和活跃维度",
                    resolutionText = "保留显式传入的维度和模型",
                    source = LessonSource.MANUAL,
                    hostId = "obs-host",
                    modelId = "obs-model",
                    ownership = LessonOwnership.MODEL_ADAPT,
                ),
                hostId = "explicit-host",
                modelId = "explicit-model",
            )
            val explicit = module.agentLessonStore.list(LessonScope.CHAT, "com.example.app")
                .single { it.triggerPattern == "显式参数优先维度触发" }
            assertEquals("explicit-host", explicit.hostId)
            assertEquals("explicit-model", explicit.modelId)

            module.distillLessonAsync(
                LessonObservation(
                    scope = LessonScope.CHAT,
                    appPackage = "com.example.app",
                    triggerText = "观察维度优先触发",
                    pitfallText = "观察维度应优先于活跃维度",
                    resolutionText = "保留观察传入的维度和模型",
                    source = LessonSource.MANUAL,
                    hostId = "obs-host-2",
                    modelId = "obs-model-2",
                    ownership = LessonOwnership.HOST_ENV,
                ),
            )
            val observed = module.agentLessonStore.list(LessonScope.CHAT, "com.example.app")
                .single { it.triggerPattern == "观察维度优先触发" }
            assertEquals("obs-host-2", observed.hostId)
            assertEquals("obs-model-2", observed.modelId)

            activeHost = "host-Z"
            activeModel = "model-Z"
            val generalRecall = module.lessonRecallContext(
                LessonScope.CHAT,
                appPackage = "com.example.app",
                queryText = "通用写入保护触发",
                limit = 20,
                charBudget = 4_000,
            )
            assertTrue(generalRecall.contains("保持默认维度以便全局召回"))
        }
    }

    @Test
    fun `soul preference persistence and proposal JSON stay inside module contract`() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val module = module(sqlite)
            assertTrue(module.rememberChatPreference("记住我偏好简洁回答"))
            assertTrue(module.soulDocument.current().entries.any { it.contains("简洁回答") })

            val cards = mutableListOf<Triple<String, ChatMessageKind, String>>()
            module.proposeSoulFromUserInput("session-1", "我偏好先给结论") { sid, kind, content, cardJson ->
                cards += Triple(sid, kind, cardJson)
            }
            assertEquals(1, cards.size)
            assertEquals("session-1", cards.single().first)
            assertEquals(ChatMessageKind.SOUL_DIFF_CARD, cards.single().second)
            val cardJson = cards.single().third
            assertTrue(cardJson.contains("baseVersion"))
            assertTrue(cardJson.contains("additions"))
            assertTrue(cardJson.contains("removals"))
            assertTrue(cardJson.contains("我偏好先给结论"))
            assertFalse(module.rememberChatPreference(""))
            assertTrue(module.soulDocument.current().entries.isNotEmpty())
        }
    }
}
