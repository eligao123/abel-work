package org.mobileagent.v2.app.quant

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class QuantPanelControllerTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `runs golden parity check asynchronously off caller thread and reports PASSED`() {
        val callerThread = Thread.currentThread()
        val workerThread = AtomicReference<Thread?>()
        val done = CountDownLatch(1)
        val states = CopyOnWriteArrayList<QuantPanelState>()
        val executor = Executors.newSingleThreadExecutor()

        try {
            val gateway = object : StubQuantGateway() {
                override fun runMa60Backtest(
                    datasetId: String,
                    symbol: String,
                    params: Ma60BacktestParams,
                ): QuantBacktestResult {
                    workerThread.set(Thread.currentThread())
                    return super.runMa60Backtest(datasetId, symbol, params)
                }
            }
            val vaultDir = tempDir.resolve("vault_async").toFile()
            val controller = QuantPanelController(
                gateway = gateway,
                importer = MkbStreamImporter(vaultDir, gateway),
                verifier = GoldenParityVerifier(gateway),
                ioExecutor = executor,
                dispatchUi = { it() },
                ensureGoldenDataset = { sampleMeta(GoldenParityExpected.DATASET_ID) },
                loadGoldenScript = { "last_close() > ma(60)" },
                onStateChanged = { state ->
                    states += state
                    if (!state.parityRunning && state.parityReport != null) done.countDown()
                },
            )

            controller.runGoldenParityCheck()
            assertTrue(done.await(5, TimeUnit.SECONDS))
            assertNotNull(workerThread.get())
            assertNotEquals(callerThread, workerThread.get())
            assertTrue(states.first().parityRunning)
            val finalState = states.last()
            assertFalse(finalState.parityRunning)
            assertEquals(ParityStatus.PASSED, finalState.parityReport?.status)
            assertEquals(GoldenParityExpected.DATASET_ID, finalState.activeDatasetId)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun `sanitizes gateway errors and unexpected paths in sandbox and import failures`() {
        val states = CopyOnWriteArrayList<QuantPanelState>()
        val gateway = object : StubQuantGateway() {
            override fun runRhaiOnDataset(
                datasetId: String,
                symbol: String,
                script: String,
                maxOps: Long,
            ): QuantSandboxResult {
                if ("loop" in script) {
                    throw QuantGatewayException(QuantErrorCode.OP_LIMIT_EXCEEDED, "Rhai 脚本超过步数上限 (50000)")
                }
                throw IllegalStateException("unexpected failure at /data/user/0/org.mobileagent/secret.mkb")
            }
        }
        val vaultDir = tempDir.resolve("vault_err").toFile()
        val controller = QuantPanelController(
            gateway = gateway,
            importer = MkbStreamImporter(vaultDir, gateway),
            verifier = GoldenParityVerifier(gateway),
            ioExecutor = { it.run() },
            dispatchUi = { it() },
            ensureGoldenDataset = { sampleMeta(GoldenParityExpected.DATASET_ID) },
            loadGoldenScript = { "last_close() > ma(60)" },
            onStateChanged = { states += it },
        )

        controller.runRhaiSandbox("golden_ma60", "510300.SH", "loop {}")
        assertEquals(
            "OP_LIMIT_EXCEEDED · Rhai 脚本超过步数上限 (50000)",
            controller.state().sandboxError,
        )

        controller.runRhaiSandbox("golden_ma60", "510300.SH", "trigger_raw_path")
        val rawErr = controller.state().sandboxError.orEmpty()
        assertFalse(rawErr.contains("/data/user/0"), "raw internal path must be redacted: $rawErr")
        assertTrue(rawErr.contains("[PATH]"))

        // Invalid local import dataset id surfaces sanitized error
        controller.importLocalDataset("../bad") { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
        assertTrue(controller.state().importError.orEmpty().startsWith("INVALID_DATASET_ID"))
    }

    @Test
    fun `runLocalDualParity runs both backtest and sandbox and surfaces both 64-char hashes`() {
        val gateway = object : StubQuantGateway() {
            override fun runMa60Backtest(
                datasetId: String,
                symbol: String,
                params: Ma60BacktestParams,
            ): QuantBacktestResult {
                assertEquals("etf_daily_ma60", datasetId)
                assertEquals("510300.SH", symbol)
                return sampleBacktestResult("397d2b74f8df160c2e5d8a0412743c4f1b681bac155ca01034cf07d6ff3aab04")
            }

            override fun runRhaiOnDataset(
                datasetId: String,
                symbol: String,
                script: String,
                maxOps: Long,
            ): QuantSandboxResult =
                sampleSandboxResult("f44a0b13cc97d91d94eacc3aa14ace8fe0e2c4d36374bb915933f485bd00fce6")
        }
        val vaultDir = tempDir.resolve("vault_dual").toFile()
        val controller = QuantPanelController(
            gateway = gateway,
            importer = MkbStreamImporter(vaultDir, gateway),
            verifier = GoldenParityVerifier(gateway),
            ioExecutor = { it.run() },
            dispatchUi = { it() },
            ensureGoldenDataset = { sampleMeta(GoldenParityExpected.DATASET_ID) },
            loadGoldenScript = { "last_close() > ma(60)" },
            onStateChanged = {},
        )

        controller.runLocalDualParity("etf_daily_ma60", "510300.SH", "if bar_count() < 60 { false } else { last_close() > ma(60) }")
        val st = controller.state()
        assertFalse(st.sandboxRunning)
        assertEquals(
            "397d2b74f8df160c2e5d8a0412743c4f1b681bac155ca01034cf07d6ff3aab04",
            st.localBacktestResult?.paritySha256,
        )
        assertEquals(
            "f44a0b13cc97d91d94eacc3aa14ace8fe0e2c4d36374bb915933f485bd00fce6",
            st.sandboxResult?.paritySha256,
        )
    }

    @Test
    fun `onTrimMemory triggers evictCache at TRIM_MEMORY_RUNNING_LOW and TRIM_MEMORY_UI_HIDDEN`() {
        val evictCalls = AtomicInteger(0)
        val gateway = object : StubQuantGateway() {
            override fun evictCache() {
                evictCalls.incrementAndGet()
            }
        }
        val vaultDir = tempDir.resolve("vault_trim").toFile()
        val controller = QuantPanelController(
            gateway = gateway,
            importer = MkbStreamImporter(vaultDir, gateway),
            verifier = GoldenParityVerifier(gateway),
            ioExecutor = { it.run() },
            dispatchUi = { it() },
            ensureGoldenDataset = { sampleMeta(GoldenParityExpected.DATASET_ID) },
            loadGoldenScript = { "last_close() > ma(60)" },
            onStateChanged = {},
        )

        // Level 5 (TRIM_MEMORY_RUNNING_MODERATE) must NOT evict.
        controller.onTrimMemory(5)
        assertEquals(0, evictCalls.get())

        // Level 10 (TRIM_MEMORY_RUNNING_LOW) and 20 (TRIM_MEMORY_UI_HIDDEN) MUST evict.
        controller.onTrimMemory(10)
        assertEquals(1, evictCalls.get())
        controller.onTrimMemory(20)
        assertEquals(2, evictCalls.get())
        assertTrue(controller.state().cacheStatus.orEmpty().contains("level=20"))
    }

    @Test
    fun `tuning candidate state survives UI detach and re-attach across rotation and promotes cleanly`() {
        val vaultDir = tempDir.resolve("vault_rotate").toFile()
        val stratDir = tempDir.resolve("strat_rotate").toFile()
        val gateway = StubQuantGateway()
        val store = StrategyVersionStore(stratDir)
        val candidateScript = "if bar_count() < 60 { false } else { last_close() > ma(20) && ma(20) > ma(60) }"
        val orchestrator = StrategyTuningOrchestrator(
            gateway = gateway,
            versionStore = store,
            diffGenerator = StrategyDiffGenerator { _, _, _, _, _ ->
                GeneratedCandidate(candidateScript, "旋转保活候选")
            },
        )
        val controller = QuantPanelController(
            gateway = gateway,
            importer = MkbStreamImporter(vaultDir, gateway),
            verifier = GoldenParityVerifier(gateway),
            ioExecutor = { it.run() },
            ensureGoldenDataset = { sampleMeta(GoldenParityExpected.DATASET_ID) },
            loadGoldenScript = { "last_close() > ma(60)" },
            versionStore = store,
            tuningOrchestrator = orchestrator,
            listVaultDatasets = { listOf("etf_daily_ma60") },
        )

        val firstViewStates = CopyOnWriteArrayList<QuantPanelState>()
        val token1 = controller.attachUi({ it() }) { firstViewStates += it }
        controller.initializeStrategyStoreAsync()
        controller.startAiTuning("收紧回撤", "golden_ma60", "510300.SH")
        assertTrue(controller.state().tuningState is TuningState.ReadyForReview)
        assertTrue("etf_daily_ma60" in controller.state().availableDatasets)

        // Simulate Activity destroy & recreate during screen rotation.
        controller.detachUi(token1)
        val reattachedStates = CopyOnWriteArrayList<QuantPanelState>()
        val token2 = controller.attachUi({ it() }) { reattachedStates += it }
        assertTrue(reattachedStates.last().tuningState is TuningState.ReadyForReview)

        // User approves on the recreated Activity.
        controller.promoteReviewedCandidate()
        assertEquals(TuningState.Idle, controller.state().tuningState)
        assertEquals(candidateScript, store.activeScript())
        assertEquals(StrategyVersionStore.BASELINE_VERSION_ID, controller.state().previousVersionId)

        controller.rollbackToPreviousVersion()
        assertEquals("last_close() > ma(60)", store.activeScript())
        controller.detachUi(token2)
    }

    @Test
    fun `preserves tuning goal draft, rhai draft, selected dataset, and pending diff across detach and reattach`() {
        val vaultDir = tempDir.resolve("vault_drafts").toFile()
        val stratDir = tempDir.resolve("strat_drafts").toFile()
        val gateway = StubQuantGateway()
        val store = StrategyVersionStore(stratDir)
        val candidateScript = "if bar_count() < 60 { false } else { last_close() > ma(30) }"
        val orchestrator = StrategyTuningOrchestrator(
            gateway = gateway,
            versionStore = store,
            diffGenerator = StrategyDiffGenerator { _, _, _, _, _ ->
                GeneratedCandidate(candidateScript, "草稿与 Diff 同步保活")
            },
        )
        val controller = QuantPanelController(
            gateway = gateway,
            importer = MkbStreamImporter(vaultDir, gateway),
            verifier = GoldenParityVerifier(gateway),
            ioExecutor = { it.run() },
            ensureGoldenDataset = { sampleMeta(GoldenParityExpected.DATASET_ID) },
            loadGoldenScript = { "last_close() > ma(60)" },
            versionStore = store,
            tuningOrchestrator = orchestrator,
            listVaultDatasets = { listOf("etf_daily_ma60") },
        )

        val token1 = controller.attachUi({ it() }) {}
        controller.initializeStrategyStoreAsync()
        controller.updateTuningGoalDraft("收紧回撤并对比 MA30 与 MA60")
        controller.updateRhaiDraft("last_close() > ma(20) // custom draft")
        controller.updateLocalDatasetIdDraft("etf_daily_ma60")
        controller.updateSelectedTuningDataset("etf_daily_ma60")
        controller.startAiTuning(
            userGoal = controller.state().tuningGoalDraft,
            datasetId = controller.state().selectedTuningDatasetId,
            symbol = "510300.SH",
        )
        assertTrue(controller.state().tuningState is TuningState.ReadyForReview)

        // Simulate Activity destroy & recreate on rotation.
        controller.detachUi(token1)
        val replayed = CopyOnWriteArrayList<QuantPanelState>()
        val token2 = controller.attachUi({ it() }) { replayed += it }

        val restored = replayed.single()
        assertEquals("收紧回撤并对比 MA30 与 MA60", restored.tuningGoalDraft)
        assertEquals("last_close() > ma(20) // custom draft", restored.rhaiDraft)
        assertEquals("etf_daily_ma60", restored.localDatasetIdDraft)
        assertEquals("etf_daily_ma60", restored.selectedTuningDatasetId)
        assertTrue(restored.tuningState is TuningState.ReadyForReview)
        val review = restored.tuningState as TuningState.ReadyForReview
        assertTrue(review.diff.hasChanges)
        assertTrue(review.diff.unifiedText.contains("+if bar_count() < 60"))
        controller.detachUi(token2)
    }

    @Test
    fun `startVoiceTuning supersedes unpromoted ReadyForReview candidate and fires onTuningOutcome`() {
        val vaultDir = tempDir.resolve("vault_supersede").toFile()
        val stratDir = tempDir.resolve("strat_supersede").toFile()
        val gateway = StubQuantGateway()
        val store = StrategyVersionStore(stratDir)
        val count = AtomicInteger(0)
        val orchestrator = StrategyTuningOrchestrator(
            gateway = gateway,
            versionStore = store,
            diffGenerator = StrategyDiffGenerator { _, goal, _, _, _ ->
                val idx = count.incrementAndGet()
                GeneratedCandidate(
                    candidateScript = "if bar_count() < ${20 * idx} { false } else { last_close() > ma(${20 * idx}) }",
                    summary = "第${idx}次：$goal",
                )
            },
        )
        val outcomes = CopyOnWriteArrayList<Pair<String?, TuningState>>()
        val controller = QuantPanelController(
            gateway = gateway,
            importer = MkbStreamImporter(vaultDir, gateway),
            verifier = GoldenParityVerifier(gateway),
            ioExecutor = { it.run() },
            ensureGoldenDataset = { sampleMeta(GoldenParityExpected.DATASET_ID) },
            loadGoldenScript = { "if bar_count() < 60 { false } else { last_close() > ma(60) }" },
            versionStore = store,
            tuningOrchestrator = orchestrator,
            onTuningOutcome = { sid, state -> outcomes += sid to state },
        )

        assertTrue(controller.startVoiceTuning("第一次调优", { true }, { true }, sessionId = "chat1"))
        assertTrue(controller.state().tuningState is TuningState.ReadyForReview)
        assertEquals(1, outcomes.size)
        // Second voice tuning supersedes unpromoted ReadyForReview without deadlocking.
        assertTrue(controller.startVoiceTuning("改成MA40", { true }, { true }, sessionId = "chat1"))
        val second = controller.state().tuningState as TuningState.ReadyForReview
        assertTrue(second.candidateScript.contains("ma(40)"))
        assertEquals(2, outcomes.size)
        assertEquals("chat1", outcomes.last().first)
    }
}
