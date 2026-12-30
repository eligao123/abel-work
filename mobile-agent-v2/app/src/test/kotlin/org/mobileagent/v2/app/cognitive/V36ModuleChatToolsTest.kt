package org.mobileagent.v2.app.cognitive

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.app.chat.tool.ChatToolCall
import org.mobileagent.v2.app.chat.tool.ChatToolExecutionContext
import org.mobileagent.v2.app.chat.tool.ChatToolExecutionResult
import org.mobileagent.v2.app.chat.tool.ChatToolRegistry
import org.mobileagent.v2.app.managed.ManagedActionKind
import org.mobileagent.v2.app.managed.ManagedAuditEventType
import org.mobileagent.v2.app.managed.ManagedAuditRecord
import org.mobileagent.v2.app.managed.ManagedPhoneConfig
import org.mobileagent.v2.app.managed.ManagedPhoneStore
import org.mobileagent.v2.app.managed.ManagedPhoneTier
import org.mobileagent.v2.app.memory.SpaceChecklistStore
import org.mobileagent.v2.app.proactive.ProactiveWatcherStore
import org.mobileagent.v2.app.remote.tunnel.AbelHostAgentChangedFile
import org.mobileagent.v2.app.remote.tunnel.AbelHostAgentEventSummary
import org.mobileagent.v2.app.remote.tunnel.AbelHostAgentReadBack
import org.mobileagent.v2.app.remote.tunnel.AbelHostAgentRunSnapshot
import org.mobileagent.v2.app.remote.tunnel.AbelHostAgentRunState
import org.mobileagent.v2.app.remote.tunnel.AbelHostAgentUsage
import org.mobileagent.v2.app.variant.DefaultVariantSessionController
import org.mobileagent.v2.app.variant.MarsVariantOrchestrator
import org.mobileagent.v2.app.variant.RuntimeCapabilitySnapshot
import org.mobileagent.v2.app.variant.VariantCapabilityProvider
import org.mobileagent.v2.app.variant.VariantToolPolicy
import org.mobileagent.v2.kernel.JdbcSqliteStore
import org.mobileagent.v2.kernel.StrictJsonCodec

class V36ModuleChatToolsTest {
    private val json = StrictJsonCodec(maxDepth = 24, rejectDuplicateKeys = true)

    private fun num(value: Any?): Long =
        (value as? StrictJsonCodec.JsonNumber)?.asLongOrNull() ?: error("expected number but was $value")

    private class FakeHostGateway(
        @Volatile var pairedHost: String? = "host-node-1",
    ) : V36ModuleChatTools.HostAgentChatGateway {
        var listCalls = 0
        var statusCalls = 0
        var failWith: Exception? = null
        val runs = mutableListOf<AbelHostAgentRunSnapshot>()
        var snapshot: AbelHostAgentRunSnapshot? = null

        override fun pairedHostId(): String? = pairedHost

        override fun listRuns(hostNodeId: String): List<AbelHostAgentRunSnapshot> {
            listCalls++
            failWith?.let { throw it }
            return runs
        }

        override fun getStatus(hostNodeId: String, runId: String): AbelHostAgentRunSnapshot {
            statusCalls++
            failWith?.let { throw it }
            return snapshot ?: error("missing fake snapshot")
        }
    }

    private class V36Env(
        var config: ManagedPhoneConfig = ManagedPhoneConfig.SAFE_DEFAULT,
        var elderCare: Boolean = false,
        val emergencyBus: EmergencyStopBus = EmergencyStopBus(),
        var nowMs: Long = 2_000L,
        pairedHost: String? = "host-node-1",
    ) : AutoCloseable {
        val sqlite = JdbcSqliteStore.openUrl("jdbc:sqlite::memory:")
        val watcherStore = ProactiveWatcherStore(sqlite) { nowMs }
        val spaceStore = SpaceChecklistStore(sqlite) { nowMs }
        val phoneStore = ManagedPhoneStore(sqlite)
        val gateway = FakeHostGateway(pairedHost)
        val registry = ChatToolRegistry()
        private val json = StrictJsonCodec(maxDepth = 24, rejectDuplicateKeys = true)
        private var idCounter = 0

        init {
            V36ModuleChatTools.registerAll(
                registry = registry,
                proactiveWatcherStore = watcherStore,
                spaceChecklistStore = spaceStore,
                hostAgentGateway = gateway,
                managedPhoneConfigProvider = { config },
                managedPhoneStoreProvider = { phoneStore },
                emergencyStopBus = emergencyBus,
                elderCareProvider = { elderCare },
                nowMsProvider = { nowMs },
                watcherIdProvider = { "pw-test-${++idCounter}" },
                taskIdProvider = { "mt-test-${++idCounter}" },
                proposalIdProvider = { "proposal-test-${++idCounter}" },
            )
        }

        override fun close() {
            sqlite.close()
        }

        fun call(name: String, args: String): ChatToolExecutionResult.Immediate {
            val context = ChatToolExecutionContext(
                sessionId = "sess-v36",
                isCurrent = { !emergencyBus.isKilled() },
            )
            val result = registry.execute(ChatToolCall("call-$name", name, args), setOf(name), context)
            assertTrue(result is ChatToolExecutionResult.Immediate, "expected Immediate result for $name")
            return result as ChatToolExecutionResult.Immediate
        }

        fun body(name: String, args: String): Map<String, Any?> = json.parseObject(call(name, args).body)
    }

    private class DiscoverEnv(
        private val flagsProvider: () -> CognitivePruningFlags = { CognitivePruningFlags() },
    ) : AutoCloseable {
        val sqlite = JdbcSqliteStore.openUrl("jdbc:sqlite::memory:")
        val registry = ChatToolRegistry()
        val emergencyBus = EmergencyStopBus()
        private val gateway = FakeHostGateway("host-node-1")
        private val controller: DefaultVariantSessionController

        init {
            V36ModuleChatTools.registerAll(
                registry = registry,
                proactiveWatcherStore = ProactiveWatcherStore(sqlite),
                spaceChecklistStore = SpaceChecklistStore(sqlite),
                hostAgentGateway = gateway,
                managedPhoneConfigProvider = { ManagedPhoneConfig.SAFE_DEFAULT },
                managedPhoneStoreProvider = { null },
                emergencyStopBus = emergencyBus,
            )
            val capabilityProvider = VariantCapabilityProvider {
                RuntimeCapabilitySnapshot(
                    remoteNodeOnline = true,
                    accessibilityAlive = true,
                    registeredTools = registry.registeredToolNames(),
                )
            }
            controller = DefaultVariantSessionController(
                orchestrator = MarsVariantOrchestrator(capabilityProvider = capabilityProvider),
                store = null,
                capabilityProvider = capabilityProvider,
                cognitiveFlagsProvider = flagsProvider,
                cognitiveCandidateProvider = null,
            )
            ProgressiveSkillTools.registerAll(
                registry = registry,
                variantSessionController = controller,
                capabilityProvider = capabilityProvider,
                flagsProvider = flagsProvider,
                variantCandidatesProvider = null,
                memoryProvider = { _, _ -> null },
                emergencyStopBus = emergencyBus,
                nowMsProvider = { 1_000L },
            )
        }

        override fun close() {
            sqlite.close()
        }

        fun discover(query: String, limit: Int = 6): ChatToolExecutionResult.Immediate {
            val context = ChatToolExecutionContext(
                sessionId = "sess-discover",
                isCurrent = { !emergencyBus.isKilled() },
            )
            val args = StrictJsonCodec.encode(mapOf("query" to query, "limit" to limit))
            val result = registry.execute(
                ChatToolCall("call-discover", ProgressiveSkillTools.TOOL_DISCOVER_TOOLS, args),
                ProgressiveSkillTools.META_TOOL_NAMES,
                context,
            )
            assertTrue(result is ChatToolExecutionResult.Immediate)
            return result as ChatToolExecutionResult.Immediate
        }

        fun admit(candidates: Set<String>): Set<String> = registry.admitDeferredTools(
            candidates,
            ChatToolExecutionContext(sessionId = "sess-admit", isCurrent = { !emergencyBus.isKilled() }),
        )
    }

    private fun snapshot(
        runId: String = "run-abc_1",
        state: AbelHostAgentRunState = AbelHostAgentRunState.RUNNING,
    ): AbelHostAgentRunSnapshot = AbelHostAgentRunSnapshot(
        runId = runId,
        backend = "claude_code",
        sessionId = "sess-host-1",
        workspaceBaseRev = "rev-abc123",
        worktreePath = "/home/user/worktrees/run-abc_1",
        branchName = "agent/run-abc_1",
        state = state,
        events = listOf(
            AbelHostAgentEventSummary(kind = "tool", summary = "已读取 src/Main.kt", isError = false, toolName = "Read"),
        ),
        readback = AbelHostAgentReadBack(
            statusPorcelain = " M src/Main.kt",
            changedFiles = listOf(AbelHostAgentChangedFile(path = "src/Main.kt", status = "M", sha256 = "a".repeat(64))),
            evidenceSha256 = "b".repeat(64),
        ),
        usage = AbelHostAgentUsage(inputTokens = 1000, outputTokens = 250, cacheReadTokens = 40),
        errorCode = null,
        errorMessage = null,
        startedMs = 1_000L,
        finishedMs = null,
    )

    @Test
    fun allTenToolsRegisteredAndPolicyContractPreserved() {
        V36Env().use { env ->
            assertEquals(10, V36ModuleChatTools.TOOL_NAMES.size)
            assertEquals(10, VariantToolPolicy.V36_MODULE_TOOLS.size)
            assertEquals(5, VariantToolPolicy.V36_READ_ONLY_TOOLS.size)
            assertEquals(1, VariantToolPolicy.V36_PROPOSAL_TOOLS.size)
            assertEquals(4, VariantToolPolicy.V36_SAFE_WRITE_TOOLS.size)
            // Existing static catalog contract stays untouched.
            assertTrue(VariantToolPolicy.V36_MODULE_TOOLS.none { it in VariantToolPolicy.ALL_KNOWN_TOOLS })
            V36ModuleChatTools.TOOL_NAMES.forEach { name ->
                assertTrue(name in env.registry.registeredToolNames(), "tool should be registered: $name")
                assertTrue(VariantToolPolicy.isKnownTool(name))
            }
            VariantToolPolicy.V36_READ_ONLY_TOOLS.forEach { assertTrue(VariantToolPolicy.isReadOnlyTool(it)) }
            VariantToolPolicy.V36_PROPOSAL_TOOLS.forEach { assertTrue(VariantToolPolicy.isReadOnlyTool(it)) }
            VariantToolPolicy.V36_SAFE_WRITE_TOOLS.forEach { assertFalse(VariantToolPolicy.isReadOnlyTool(it)) }
        }
    }

    @Test
    fun proactiveWatcherListAndCreateHappyPath() {
        V36Env().use { env ->
            val create = env.call(
                V36ModuleChatTools.TOOL_PROACTIVE_WATCHER_CREATE,
                """{"kind":"REMINDER","title":"喝水提醒","target":"每两小时一次","interval_minutes":30}""",
            )
            assertEquals("ok", create.status)
            val createBody = json.parseObject(create.body)
            assertEquals(true, createBody["ok"])
            assertEquals("created", createBody["status"])
            val watcher = createBody["watcher"] as Map<*, *>
            assertEquals("pw-test-1", watcher["watcher_id"])
            assertEquals("REMINDER", watcher["kind"])
            assertEquals(30, num(watcher["interval_minutes"]).toInt())

            val urlCreate = env.call(
                V36ModuleChatTools.TOOL_PROACTIVE_WATCHER_CREATE,
                """{"kind":"URL_CHANGE","title":"商品页变化","target":"https://example.com/item/42"}""",
            )
            assertEquals("ok", urlCreate.status)

            val list = env.call(V36ModuleChatTools.TOOL_PROACTIVE_WATCHER_LIST, """{"limit":5}""")
            assertEquals("ok", list.status)
            val listBody = json.parseObject(list.body)
            assertEquals(2, num(listBody["watcher_count"]).toInt())
            assertEquals(2, (listBody["watchers"] as List<*>).size)
            assertTrue((listBody["alerts"] as List<*>).isEmpty())
        }
    }

    @Test
    fun proactiveWatcherCreateRejectsUnsafeTargetsKindsAndElderCare() {
        V36Env().use { env ->
            val http = env.body(
                V36ModuleChatTools.TOOL_PROACTIVE_WATCHER_CREATE,
                """{"kind":"URL_CHANGE","title":"不安全","target":"http://example.com/news"}""",
            )
            assertEquals(false, http["ok"])
            assertEquals(ProactiveWatcherStore.REASON_INVALID_TARGET, http["reason_code"])

            val privateIp = env.body(
                V36ModuleChatTools.TOOL_PROACTIVE_WATCHER_CREATE,
                """{"kind":"URL_CHANGE","title":"内网","target":"https://192.168.1.20/status"}""",
            )
            assertEquals(false, privateIp["ok"])
            assertEquals(ProactiveWatcherStore.REASON_INVALID_TARGET, privateIp["reason_code"])

            val hostWatcher = env.body(
                V36ModuleChatTools.TOOL_PROACTIVE_WATCHER_CREATE,
                """{"kind":"HOST_WATCHER","title":"宿主守望","target":"x"}""",
            )
            assertEquals(false, hostWatcher["ok"])
            assertEquals("HOST_WATCHER_NOT_ALLOWED", hostWatcher["reason_code"])

            assertTrue(env.watcherStore.list().isEmpty())

            env.elderCare = true
            val elder = env.body(
                V36ModuleChatTools.TOOL_PROACTIVE_WATCHER_CREATE,
                """{"kind":"REMINDER","title":"关怀模式提醒"}""",
            )
            assertEquals(false, elder["ok"])
            assertEquals("ELDER_CARE_LOCKED", elder["reason_code"])
            assertTrue(env.watcherStore.list().isEmpty())
        }
    }

    @Test
    fun spaceBoardAddItemToggleAndReadHappyPath() {
        V36Env().use { env ->
            val add = env.call(
                V36ModuleChatTools.TOOL_SPACE_BOARD_ADD_ITEM,
                """{"workstream_id":"ws-trip","text":"订机票"}""",
            )
            assertEquals("ok", add.status)
            val addBody = json.parseObject(add.body)
            val item = addBody["item"] as Map<*, *>
            val itemId = item["item_id"] as String
            assertEquals(false, item["checked"])

            val toggle = env.call(
                V36ModuleChatTools.TOOL_SPACE_BOARD_ADD_ITEM,
                """{"workstream_id":"ws-trip","item_id":"$itemId","checked":true}""",
            )
            assertEquals("ok", toggle.status)
            val toggleBody = json.parseObject(toggle.body)
            assertEquals("updated", toggleBody["status"])
            assertEquals(1, num((toggleBody["progress"] as Map<*, *>)["completed"]).toInt())

            val read = env.body(V36ModuleChatTools.TOOL_SPACE_BOARD_READ, """{"workstream_id":"ws-trip"}""")
            assertEquals(true, read["ok"])
            val progress = read["progress"] as Map<*, *>
            assertEquals(1, num(progress["completed"]).toInt())
            assertEquals(1, num(progress["total"]).toInt())
            val items = read["items"] as List<*>
            assertEquals(1, items.size)
            assertEquals(true, (items[0] as Map<*, *>)["checked"])

            // Unknown item id is rejected.
            val unknown = env.body(
                V36ModuleChatTools.TOOL_SPACE_BOARD_ADD_ITEM,
                """{"workstream_id":"ws-trip","item_id":"missing-item","checked":true}""",
            )
            assertEquals(false, unknown["ok"])
            assertEquals("ITEM_NOT_FOUND", unknown["reason_code"])
        }
    }

    @Test
    fun spaceBoardAddCardEnforcesHttpsOnlyLinkValidation() {
        V36Env().use { env ->
            val link = env.call(
                V36ModuleChatTools.TOOL_SPACE_BOARD_ADD_CARD,
                """{"workstream_id":"ws-trip","kind":"LINK","title":"比价链接","detail":"https://example.com/deal/1"}""",
            )
            assertEquals("ok", link.status)
            val linkBody = json.parseObject(link.body)
            val card = linkBody["card"] as Map<*, *>
            assertEquals("LINK", card["kind"])

            val price = env.call(
                V36ModuleChatTools.TOOL_SPACE_BOARD_ADD_CARD,
                """{"workstream_id":"ws-trip","kind":"PRICE_SNAPSHOT","title":"比价卡","detail":"机票 ¥1999"}""",
            )
            assertEquals("ok", price.status)

            val http = env.body(
                V36ModuleChatTools.TOOL_SPACE_BOARD_ADD_CARD,
                """{"workstream_id":"ws-trip","kind":"LINK","title":"非HTTPS","detail":"http://example.com/deal"}""",
            )
            assertEquals(false, http["ok"])
            assertEquals(SpaceChecklistStore.REASON_INVALID_LINK, http["reason_code"])

            val privateIp = env.body(
                V36ModuleChatTools.TOOL_SPACE_BOARD_ADD_CARD,
                """{"workstream_id":"ws-trip","kind":"LINK","title":"内网","detail":"https://10.0.0.5/admin"}""",
            )
            assertEquals(false, privateIp["ok"])
            assertEquals(SpaceChecklistStore.REASON_INVALID_LINK, privateIp["reason_code"])

            val localhost = env.body(
                V36ModuleChatTools.TOOL_SPACE_BOARD_ADD_CARD,
                """{"workstream_id":"ws-trip","kind":"LINK","title":"本机","detail":"https://localhost:8080/"}""",
            )
            assertEquals(false, localhost["ok"])
            assertEquals(SpaceChecklistStore.REASON_INVALID_LINK, localhost["reason_code"])

            val read = env.body(V36ModuleChatTools.TOOL_SPACE_BOARD_READ, """{"workstream_id":"ws-trip"}""")
            assertEquals(2, (read["cards"] as List<*>).size)
        }
    }

    @Test
    fun emergencyStopBlocksMutatingAndProposalTools() {
        V36Env().use { env ->
            env.emergencyBus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)

            val watcher = env.body(
                V36ModuleChatTools.TOOL_PROACTIVE_WATCHER_CREATE,
                """{"kind":"REMINDER","title":"急停不应创建"}""",
            )
            assertEquals(false, watcher["ok"])
            assertEquals("emergency_stopped", watcher["reason_code"])
            assertTrue(env.watcherStore.list().isEmpty())

            val item = env.body(
                V36ModuleChatTools.TOOL_SPACE_BOARD_ADD_ITEM,
                """{"workstream_id":"ws-trip","text":"急停不应写入"}""",
            )
            assertEquals(false, item["ok"])
            assertEquals("emergency_stopped", item["reason_code"])
            assertTrue(env.spaceStore.listChecklist("ws-trip").isEmpty())

            val card = env.body(
                V36ModuleChatTools.TOOL_SPACE_BOARD_ADD_CARD,
                """{"workstream_id":"ws-trip","kind":"FACT","title":"x","detail":"y"}""",
            )
            assertEquals(false, card["ok"])
            assertEquals("emergency_stopped", card["reason_code"])
            assertTrue(env.spaceStore.listCards("ws-trip").isEmpty())

            env.config = ManagedPhoneConfig(
                tier = ManagedPhoneTier.L0_READ_ONLY_BUTLER,
                expiresAtMs = 60_000L,
                allowedPackages = setOf("com.example.notes"),
            )
            val enqueue = env.body(
                V36ModuleChatTools.TOOL_MANAGED_PHONE_ENQUEUE_TASK,
                """{"action_kind":"NOTIFICATION_TRIAGE","target_package":"com.example.notes"}""",
            )
            assertEquals(false, enqueue["ok"])
            assertTrue(env.phoneStore.listTasks().isEmpty())

            val propose = env.body(
                V36ModuleChatTools.TOOL_HOST_AGENT_PROPOSE_RUN,
                """{"backend":"claude_code","prompt":"修复构建"}""",
            )
            assertEquals(false, propose["ok"])
            assertEquals("emergency_stopped", propose["reason_code"])
            assertEquals(0, env.gateway.listCalls)
            assertEquals(0, env.gateway.statusCalls)
        }
    }

    @Test
    fun managedPhoneEnqueueUsesGateAndNeverElevatesTierOrWhitelist() {
        val l0Config = ManagedPhoneConfig(
            tier = ManagedPhoneTier.L0_READ_ONLY_BUTLER,
            expiresAtMs = 60_000L,
            allowedPackages = setOf("com.example.notes"),
            allowedActions = setOf(ManagedActionKind.FILL_FORM),
        )
        V36Env(config = l0Config).use { env ->
            // L0 mutating action → human approval required, never queued.
            val l0Mutating = env.call(
                V36ModuleChatTools.TOOL_MANAGED_PHONE_ENQUEUE_TASK,
                """{"action_kind":"FILL_FORM","target_package":"com.example.notes"}""",
            )
            assertEquals("awaiting_approval", l0Mutating.status)
            val l0Body = json.parseObject(l0Mutating.body)
            assertEquals("AWAITING_APPROVAL", l0Body["outcome"])
            assertEquals("L0_MUTATING_REQUIRES_HUMAN", l0Body["reason_code"])
            assertEquals(false, l0Body["config_mutated"])
            assertEquals("L0_READ_ONLY_BUTLER", l0Body["tier"])
            assertTrue(env.phoneStore.listTasks().isEmpty())

            // L0 read-only action → queued at the configured tier only.
            val readOnly = env.call(
                V36ModuleChatTools.TOOL_MANAGED_PHONE_ENQUEUE_TASK,
                """{"action_kind":"NOTIFICATION_TRIAGE","target_package":"com.example.notes"}""",
            )
            assertEquals("ok", readOnly.status)
            val readOnlyBody = json.parseObject(readOnly.body)
            assertEquals("QUEUED", readOnlyBody["outcome"])
            assertEquals("L0_READ_ONLY_BUTLER", readOnlyBody["tier"])
            val queued = env.phoneStore.listTasks()
            assertEquals(1, queued.size)
            assertEquals(ManagedPhoneTier.L0_READ_ONLY_BUTLER, queued[0].tier)
            assertEquals("com.example.notes", queued[0].targetPackage)
            assertEquals(l0Config, env.config)

            // Permanently prohibited action → DENIED with reason.
            val prohibited = env.call(
                V36ModuleChatTools.TOOL_MANAGED_PHONE_ENQUEUE_TASK,
                """{"action_kind":"PAYMENT_TRANSFER","target_package":"com.example.notes"}""",
            )
            assertEquals("denied", prohibited.status)
            val prohibitedBody = json.parseObject(prohibited.body)
            assertEquals("DENIED", prohibitedBody["outcome"])
            assertEquals("PROHIBITED_ACTION_KIND", prohibitedBody["reason_code"])
            assertEquals(1, env.phoneStore.listTasks().size)

            // Elder care blocks even read-only actions.
            env.elderCare = true
            val elder = env.call(
                V36ModuleChatTools.TOOL_MANAGED_PHONE_ENQUEUE_TASK,
                """{"action_kind":"NOTIFICATION_TRIAGE","target_package":"com.example.notes"}""",
            )
            assertEquals("denied", elder.status)
            assertEquals("ELDER_CARE_LOCKED", json.parseObject(elder.body)["reason_code"])
            assertEquals(1, env.phoneStore.listTasks().size)
        }

        // L1: whitelist both package + action → ALLOW; missing whitelist entry escalates to human.
        val l1Config = ManagedPhoneConfig(
            tier = ManagedPhoneTier.L1_WHITELIST_AGENT,
            expiresAtMs = 60_000L,
            allowedPackages = setOf("com.example.notes"),
            allowedActions = setOf(ManagedActionKind.FILL_FORM),
        )
        V36Env(config = l1Config).use { env ->
            val allow = env.call(
                V36ModuleChatTools.TOOL_MANAGED_PHONE_ENQUEUE_TASK,
                """{"action_kind":"FILL_FORM","target_package":"com.example.notes"}""",
            )
            assertEquals("ok", allow.status)
            val allowBody = json.parseObject(allow.body)
            assertEquals("QUEUED", allowBody["outcome"])
            assertEquals("ALLOWED_WHITELISTED", allowBody["reason_code"])

            val pkgNotWhitelisted = env.call(
                V36ModuleChatTools.TOOL_MANAGED_PHONE_ENQUEUE_TASK,
                """{"action_kind":"FILL_FORM","target_package":"com.example.other"}""",
            )
            assertEquals("awaiting_approval", pkgNotWhitelisted.status)
            assertEquals("PACKAGE_NOT_IN_WHITELIST", json.parseObject(pkgNotWhitelisted.body)["reason_code"])

            val actionNotWhitelisted = env.call(
                V36ModuleChatTools.TOOL_MANAGED_PHONE_ENQUEUE_TASK,
                """{"action_kind":"SEND_MESSAGE","target_package":"com.example.notes"}""",
            )
            assertEquals("awaiting_approval", actionNotWhitelisted.status)
            assertEquals("ACTION_NOT_IN_WHITELIST", json.parseObject(actionNotWhitelisted.body)["reason_code"])

            assertEquals(1, env.phoneStore.listTasks().size)
            assertEquals(l1Config, env.config)
        }
    }

    @Test
    fun managedPhoneStatusReturnsCountsAndSanitizedAuditWithoutRawNotificationPii() {
        val config = ManagedPhoneConfig(
            tier = ManagedPhoneTier.L1_WHITELIST_AGENT,
            expiresAtMs = 60_000L,
            allowedPackages = setOf("com.example.notes"),
            allowedActions = setOf(ManagedActionKind.FILL_FORM),
        )
        V36Env(config = config, nowMs = 2_000L).use { env ->
            env.call(
                V36ModuleChatTools.TOOL_MANAGED_PHONE_ENQUEUE_TASK,
                """{"action_kind":"NOTIFICATION_TRIAGE","target_package":"com.example.notes"}""",
            )
            env.call(
                V36ModuleChatTools.TOOL_MANAGED_PHONE_ENQUEUE_TASK,
                """{"action_kind":"PAYMENT_TRANSFER","target_package":"com.example.notes"}""",
            )
            // Raw notification-like text must never survive store sanitization or tool output.
            env.phoneStore.appendAudit(
                ManagedAuditRecord(
                    timestampMs = 1_900L,
                    eventType = ManagedAuditEventType.NOTIFICATION_TRIAGED,
                    tier = ManagedPhoneTier.L1_WHITELIST_AGENT,
                    reasonCode = "otp 123456 raw notification text",
                ),
            )
            val status = env.call(V36ModuleChatTools.TOOL_MANAGED_PHONE_STATUS, """{"audit_limit":10}""")
            assertEquals("ok", status.status)
            assertFalse(status.body.contains("123456"), "raw notification text must not leak")
            assertFalse(status.body.contains("raw notification"))
            val body = json.parseObject(status.body)
            assertEquals("L1_WHITELIST_AGENT", body["tier"])
            assertEquals(true, body["active"])
            assertEquals(58_000L, num(body["remaining_ms"]))
            assertEquals(1, num(body["allowed_package_count"]).toInt())
            assertEquals(1, num(body["allowed_action_count"]).toInt())
            val counts = body["counts"] as Map<*, *>
            assertEquals(1, num(counts["queued"]).toInt())
            assertEquals(1, num(counts["total"]).toInt())
            val auditSummary = body["audit_summary"] as List<*>
            assertTrue(auditSummary.size >= 3)
            val eventTypes = auditSummary.map { (it as Map<*, *>)["event_type"] }
            assertTrue(eventTypes.contains("TASK_QUEUED"))
            assertTrue(eventTypes.contains("TASK_BLOCKED"))
            assertTrue(eventTypes.contains("NOTIFICATION_TRIAGED"))
            // The unsafe reason code was dropped to null by the store.
            val triaged = auditSummary.map { it as Map<*, *> }.first { it["event_type"] == "NOTIFICATION_TRIAGED" }
            assertEquals(null, triaged["reason_code"])
        }
    }

    @Test
    fun hostAgentToolsReturnStructuredUnpairedWhenOffline() {
        V36Env(pairedHost = null).use { env ->
            val list = env.call(V36ModuleChatTools.TOOL_HOST_AGENT_LIST, "{}")
            assertEquals("HOST_UNPAIRED", list.status)
            assertEquals("HOST_UNPAIRED", json.parseObject(list.body)["reason_code"])

            val status = env.call(V36ModuleChatTools.TOOL_HOST_AGENT_STATUS, """{"run_id":"run-abc_1"}""")
            assertEquals("HOST_UNPAIRED", status.status)
            assertEquals("HOST_UNPAIRED", json.parseObject(status.body)["reason_code"])

            val propose = env.call(
                V36ModuleChatTools.TOOL_HOST_AGENT_PROPOSE_RUN,
                """{"backend":"claude_code","prompt":"修复构建"}""",
            )
            assertEquals("HOST_UNPAIRED", propose.status)
            assertEquals("HOST_UNPAIRED", json.parseObject(propose.body)["reason_code"])
            assertEquals(0, env.gateway.listCalls)
            assertEquals(0, env.gateway.statusCalls)
        }
    }

    @Test
    fun hostAgentListAndStatusAreReadOnlySummaries() {
        V36Env().use { env ->
            val first = snapshot("run-abc_1", AbelHostAgentRunState.RUNNING)
            val second = snapshot("run-def_2", AbelHostAgentRunState.COMPLETED)
            env.gateway.runs += listOf(first, second)
            env.gateway.snapshot = first

            val list = env.call(V36ModuleChatTools.TOOL_HOST_AGENT_LIST, """{"limit":1}""")
            assertEquals("ok", list.status)
            val listBody = json.parseObject(list.body)
            assertEquals(1, num(listBody["count"]).toInt())
            val run = (listBody["runs"] as List<*>)[0] as Map<*, *>
            assertEquals("run-abc_1", run["run_id"])
            assertEquals("claude_code", run["backend"])
            assertEquals("running", run["state"])
            assertEquals(1, num(run["changed_file_count"]).toInt())
            assertEquals(1, env.gateway.listCalls)

            val invalid = env.call(V36ModuleChatTools.TOOL_HOST_AGENT_STATUS, """{"run_id":"../etc/passwd"}""")
            assertEquals("invalid_arguments", invalid.status)
            assertEquals(0, env.gateway.statusCalls)

            val status = env.call(V36ModuleChatTools.TOOL_HOST_AGENT_STATUS, """{"run_id":"run-abc_1"}""")
            assertEquals("ok", status.status)
            val statusBody = json.parseObject(status.body)
            assertEquals("run-abc_1", statusBody["run_id"])
            assertEquals("claude_code", statusBody["backend"])
            assertEquals("running", statusBody["state"])
            assertEquals("agent/run-abc_1", statusBody["branch_name"])
            assertEquals(1, num(statusBody["changed_file_count"]).toInt())
            assertEquals(1290L, num((statusBody["usage"] as Map<*, *>)["total_tokens"]))
            val files = statusBody["changed_files"] as List<*>
            assertEquals("src/Main.kt", (files[0] as Map<*, *>)["path"])
            val events = statusBody["recent_events"] as List<*>
            assertEquals("Read", (events[0] as Map<*, *>)["tool_name"])
            assertEquals(1, env.gateway.statusCalls)
        }
    }

    @Test
    fun hostAgentProposeRunIsProposalOnlyAndRejectsUnsafeBackends() {
        V36Env().use { env ->
            val propose = env.call(
                V36ModuleChatTools.TOOL_HOST_AGENT_PROPOSE_RUN,
                """{"backend":"claude_code","prompt":"重构登录模块并补充单测","workspace_dir":"/home/user/project","timeout_secs":300,"token_budget_limit":50000}""",
            )
            assertEquals("ok", propose.status)
            val body = json.parseObject(propose.body)
            assertEquals("PROPOSAL_ONLY", body["outcome"])
            assertEquals("proposal_pending_human_confirmation", body["status"])
            assertEquals(false, body["executed"])
            assertEquals(true, body["requires_human_confirmation"])
            assertEquals("电脑工作台", body["confirm_in"])
            val proposal = body["proposal"] as Map<*, *>
            assertEquals("claude_code", proposal["backend"])
            assertEquals("Claude Code", proposal["backend_label"])
            assertEquals(300L, num(proposal["timeout_secs"]))
            assertEquals(50000L, num(proposal["token_budget_limit"]))
            assertEquals(64, (proposal["prompt_sha256"] as String).length)
            // Proposal path must never touch host agent RPCs (no agent.run invocation exists here).
            assertEquals(0, env.gateway.listCalls)
            assertEquals(0, env.gateway.statusCalls)

            val dsh = env.call(
                V36ModuleChatTools.TOOL_HOST_AGENT_PROPOSE_RUN,
                """{"backend":"dsh","prompt":"列出目录"}""",
            )
            assertEquals("rejected", dsh.status)
            val dshBody = json.parseObject(dsh.body)
            assertEquals(false, dshBody["ok"])
            assertEquals("BACKEND_NOT_ALLOWED", dshBody["reason_code"])

            val unknown = env.call(
                V36ModuleChatTools.TOOL_HOST_AGENT_PROPOSE_RUN,
                """{"backend":"aider","prompt":"改代码"}""",
            )
            assertEquals("rejected", unknown.status)
            assertEquals("BACKEND_NOT_ALLOWED", json.parseObject(unknown.body)["reason_code"])

            val codex = env.call(
                V36ModuleChatTools.TOOL_HOST_AGENT_PROPOSE_RUN,
                """{"backend":"codex","prompt":"检查构建"}""",
            )
            assertEquals("ok", codex.status)
            assertEquals("codex", ((json.parseObject(codex.body)["proposal"] as Map<*, *>)["backend"]))

            assertEquals("invalid_arguments", env.call(
                V36ModuleChatTools.TOOL_HOST_AGENT_PROPOSE_RUN,
                """{"backend":"claude_code","prompt":"   "}""",
            ).status)
            assertEquals("invalid_arguments", env.call(
                V36ModuleChatTools.TOOL_HOST_AGENT_PROPOSE_RUN,
                "{\"backend\":\"claude_code\",\"prompt\":\"bad\\u0000prompt\"}",
            ).status)
            assertEquals("invalid_arguments", env.call(
                V36ModuleChatTools.TOOL_HOST_AGENT_PROPOSE_RUN,
                """{"backend":"claude_code","prompt":"ok","timeout_secs":5}""",
            ).status)
            assertNotNull(body["proposal_id"])
            assertEquals(0, env.gateway.listCalls)
            assertEquals(0, env.gateway.statusCalls)
        }
    }

    @Test
    fun discoverToolsFindsV36ModulesByChineseAndEnglishKeywords() {
        DiscoverEnv().use { env ->
            val watcherZh = env.discover("主动守望 提醒 每日简报 盯网页")
            assertTrue(
                watcherZh.unlockedTools.containsAll(
                    setOf(
                        V36ModuleChatTools.TOOL_PROACTIVE_WATCHER_LIST,
                        V36ModuleChatTools.TOOL_PROACTIVE_WATCHER_CREATE,
                    ),
                ),
                "unlocked=${watcherZh.unlockedTools}",
            )
            val watcherEn = env.discover("proactive watcher reminder daily brief")
            assertTrue(
                watcherEn.unlockedTools.containsAll(
                    setOf(
                        V36ModuleChatTools.TOOL_PROACTIVE_WATCHER_LIST,
                        V36ModuleChatTools.TOOL_PROACTIVE_WATCHER_CREATE,
                    ),
                ),
                "unlocked=${watcherEn.unlockedTools}",
            )

            val spaceZh = env.discover("空间看板 空间清单 卡片 比价卡")
            assertTrue(
                spaceZh.unlockedTools.containsAll(
                    setOf(
                        V36ModuleChatTools.TOOL_SPACE_BOARD_READ,
                        V36ModuleChatTools.TOOL_SPACE_BOARD_ADD_ITEM,
                        V36ModuleChatTools.TOOL_SPACE_BOARD_ADD_CARD,
                    ),
                ),
                "unlocked=${spaceZh.unlockedTools}",
            )
            val spaceEn = env.discover("space board checklist card price")
            assertTrue(
                spaceEn.unlockedTools.containsAll(
                    setOf(
                        V36ModuleChatTools.TOOL_SPACE_BOARD_READ,
                        V36ModuleChatTools.TOOL_SPACE_BOARD_ADD_ITEM,
                        V36ModuleChatTools.TOOL_SPACE_BOARD_ADD_CARD,
                    ),
                ),
                "unlocked=${spaceEn.unlockedTools}",
            )

            val phoneZh = env.discover("AI 全托管手机 托管队列 托管日报 托管状态")
            assertTrue(
                phoneZh.unlockedTools.containsAll(
                    setOf(
                        V36ModuleChatTools.TOOL_MANAGED_PHONE_STATUS,
                        V36ModuleChatTools.TOOL_MANAGED_PHONE_ENQUEUE_TASK,
                    ),
                ),
                "unlocked=${phoneZh.unlockedTools}",
            )
            val phoneEn = env.discover("managed phone queue status")
            assertTrue(
                phoneEn.unlockedTools.containsAll(
                    setOf(
                        V36ModuleChatTools.TOOL_MANAGED_PHONE_STATUS,
                        V36ModuleChatTools.TOOL_MANAGED_PHONE_ENQUEUE_TASK,
                    ),
                ),
                "unlocked=${phoneEn.unlockedTools}",
            )

            val hostZh = env.discover("电脑主机 Claude Code Codex 写代码 进度")
            assertTrue(
                hostZh.unlockedTools.containsAll(
                    setOf(
                        V36ModuleChatTools.TOOL_HOST_AGENT_LIST,
                        V36ModuleChatTools.TOOL_HOST_AGENT_STATUS,
                        V36ModuleChatTools.TOOL_HOST_AGENT_PROPOSE_RUN,
                    ),
                ),
                "unlocked=${hostZh.unlockedTools}",
            )
            val hostEn = env.discover("host agent cli claude code progress")
            assertTrue(
                hostEn.unlockedTools.containsAll(
                    setOf(
                        V36ModuleChatTools.TOOL_HOST_AGENT_LIST,
                        V36ModuleChatTools.TOOL_HOST_AGENT_STATUS,
                        V36ModuleChatTools.TOOL_HOST_AGENT_PROPOSE_RUN,
                    ),
                ),
                "unlocked=${hostEn.unlockedTools}",
            )
        }
    }

    @Test
    fun discoverAdmitsV36SafeWriteToolsButRespectsElderCareAndEmergencyStop() {
        DiscoverEnv().use { env ->
            val admitted = env.admit(
                setOf(
                    V36ModuleChatTools.TOOL_PROACTIVE_WATCHER_CREATE,
                    V36ModuleChatTools.TOOL_SPACE_BOARD_ADD_ITEM,
                    V36ModuleChatTools.TOOL_SPACE_BOARD_ADD_CARD,
                    V36ModuleChatTools.TOOL_MANAGED_PHONE_ENQUEUE_TASK,
                    VariantToolPolicy.TOOL_RUN_AUDITED_NODE_COMMAND,
                ),
            )
            assertTrue(admitted.containsAll(VariantToolPolicy.V36_SAFE_WRITE_TOOLS), "admitted=$admitted")
            // High-risk audited command must never be admitted through discover_tools.
            assertFalse(VariantToolPolicy.TOOL_RUN_AUDITED_NODE_COMMAND in admitted)

            env.emergencyBus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
            assertTrue(env.admit(VariantToolPolicy.V36_SAFE_WRITE_TOOLS).isEmpty())
        }

        DiscoverEnv(flagsProvider = { CognitivePruningFlags(elderCare = true) }).use { env ->
            val elderDiscover = env.discover("主动守望 提醒 空间看板 清单 托管手机 电脑主机")
            assertTrue(
                elderDiscover.unlockedTools.none {
                    it.contains("host_agent") || it.contains("managed_phone")
                },
                "unlocked=${elderDiscover.unlockedTools}",
            )
            assertFalse(V36ModuleChatTools.TOOL_PROACTIVE_WATCHER_CREATE in env.admit(VariantToolPolicy.V36_SAFE_WRITE_TOOLS))
        }
    }
}