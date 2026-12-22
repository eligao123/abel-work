package org.mobileagent.v2.app.shopping

import android.os.Handler
import org.mobileagent.v2.app.AppResolveResult
import org.mobileagent.v2.app.CrossModuleActivityBoard
import org.mobileagent.v2.app.CrossModuleActivityBoard.Module
import org.mobileagent.v2.app.CrossModuleActivityBoard.Status
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.GuiExecutionLease
import org.mobileagent.v2.app.Mode1Capture
import org.mobileagent.v2.app.skill.GuiCapabilityDriver
import org.mobileagent.v2.app.skill.SqliteSkillRegistryStore
import org.mobileagent.v2.app.skill.WorkstationSkillBridge
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.spi.feedback.FeedbackEvent
import java.util.concurrent.Executor

/** Pure mapping from shopping comparison completion state to the activity-board update. */
internal data class ShoppingCompletionSummary(
    val status: Status,
    val summary: String,
)

internal object ShoppingStatusMapper {
    fun completionSummary(phase: PriceCompareUiPhase, quoteCount: Int, firstQuoteLine: String?): ShoppingCompletionSummary =
        when (phase) {
            PriceCompareUiPhase.COMPLETED -> {
                if (quoteCount <= 0 || firstQuoteLine == null) {
                    ShoppingCompletionSummary(Status.FAILED, "暂无可核验的报价。")
                } else {
                    ShoppingCompletionSummary(Status.SUCCEEDED, "已整理 $quoteCount 条报价。首条：$firstQuoteLine")
                }
            }
            PriceCompareUiPhase.YIELDED_FOR_HUMAN ->
                ShoppingCompletionSummary(Status.PAUSED_FOR_HUMAN, "遇到登录或安全确认，需要你在应用里接手。")
            PriceCompareUiPhase.HALTED_EMERGENCY_STOP ->
                ShoppingCompletionSummary(Status.BLOCKED, "急停已触发，比价已中止。")
            else -> ShoppingCompletionSummary(Status.FAILED, "比价未能完成。")
        }

    fun safeCompletionSummary(
        phase: PriceCompareUiPhase,
        quotesProvider: () -> List<PriceCompareQuoteRow>,
    ): ShoppingCompletionSummary = runCatching {
        val quotes = quotesProvider()
        completionSummary(phase, quotes.size, quotes.firstOrNull()?.formattedLine)
    }.getOrElse {
        ShoppingCompletionSummary(Status.FAILED, "比价未能完成。")
    }
}

/**
 * Runtime module assembling the parallel price-comparison subsystem and projecting
 * its state into the activity board. UI/controller implementations remain untouched.
 */
internal class ShoppingRuntimeModule(
    private val registryProvider: () -> SqliteSkillRegistryStore,
    private val skillBridgeProvider: () -> WorkstationSkillBridge,
    private val guiDriverProvider: () -> GuiCapabilityDriver,
    private val captureProvider: () -> Mode1Capture?,
    private val ioExecutorProvider: () -> Executor,
    private val emergencyStopBus: EmergencyStopBus,
    private val guiLease: GuiExecutionLease,
    private val resolveInstalledPackage: (String) -> AppResolveResult,
    private val mainHandler: Handler,
    private val activityBoard: CrossModuleActivityBoard,
    private val emitFeedback: (FeedbackEvent) -> Unit,
) {
    val priceCompareBlackboard: PriceCompareBlackboard by lazy {
        PriceCompareBlackboard()
    }

    val parallelPriceCompareRunner: ParallelPriceCompareRunner by lazy {
        val registry = registryProvider()
        DefaultPriceCompareSkillSeed.ensureSeeded(registry = registry)
        ParallelPriceCompareRunner(
            skillBridge = skillBridgeProvider(),
            guiDriver = guiDriverProvider(),
            blackboard = priceCompareBlackboard,
            captureProvider = captureProvider,
            gate1 = Gate1TaintScanner(),
            emergencyStopBus = emergencyStopBus,
            seedInitializer = { nowMs ->
                DefaultPriceCompareSkillSeed.ensureSeeded(
                    registry = registry,
                    nowEpochMs = nowMs,
                )
            },
        )
    }

    private val priceCompareUi = lazy {
        PriceCompareUiController(
            runner = parallelPriceCompareRunner,
            ioExecutor = ioExecutorProvider(),
            emergencyStopBus = emergencyStopBus,
            guiLease = guiLease,
            isPlatformInstalled = { target ->
                resolveInstalledPackage(target.packageName) is AppResolveResult.Resolved
            },
        ).also { controller ->
            var previous = controller.currentState()
            controller.attachUi(dispatchUi = { mainHandler.post(it) }) { state ->
                val handoff = state.requiresHumanHandoff && !previous.requiresHumanHandoff
                val ready = state.phase == PriceCompareUiPhase.COMPLETED &&
                    previous.phase == PriceCompareUiPhase.RUNNING && state.rankedQuotes.isNotEmpty()
                if (previous.isRunning && !state.isRunning) {
                    val title = "应用比价 ${state.query}"
                    val completion = ShoppingStatusMapper.safeCompletionSummary(state.phase) { state.rankedQuotes }
                    activityBoard.record(Module.BACKGROUND_CAPABILITY, completion.status, title, completion.summary)
                }
                previous = state
                if ((handoff || ready) && !emergencyStopBus.isKilled()) {
                    emitFeedback(FeedbackEvent.INTERVENTION_REQUIRED)
                }
            }
        }
    }

    val priceCompareUiController: PriceCompareUiController get() = priceCompareUi.value

    fun isPriceComparisonRunning(): Boolean = priceCompareUi.isInitialized() &&
        priceCompareUiController.currentState().phase == PriceCompareUiPhase.RUNNING

    fun cancelPriceComparisonIfCreated() {
        if (priceCompareUi.isInitialized() && priceCompareUiController.currentState().isRunning) {
            priceCompareUiController.cancelComparison()
        }
    }
}