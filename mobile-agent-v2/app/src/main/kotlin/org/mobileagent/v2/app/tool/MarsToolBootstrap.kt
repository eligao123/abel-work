package org.mobileagent.v2.app.tool

import org.mobileagent.v2.app.order.OrderAuditLedger
import org.mobileagent.v2.app.order.OrderOfflineReplay

data class MarsToolPorts(
    val ui: UiControlPort,
    val perception: PerceptionQueryPort,
    val externalDiag: ExternalDiagPort,
    val taskState: TaskStateStore = TaskStateStore(),
    val orderAuditLedger: OrderAuditLedger? = null,
    val orderOfflineReplay: OrderOfflineReplay? = null,
    val executionTools: org.mobileagent.v2.app.execution.ExecutionTools? = null,
)

class MarsToolRuntime(
    val registry: ToolRegistry,
    val pipeline: ToolPipeline,
    val taskStateStore: TaskStateStore,
) {
    companion object {
        fun create(
            ports: MarsToolPorts,
            policy: ToolPolicyEvaluator? = null,
            audit: ToolAuditSink = ToolAuditSink {},
            highRiskApprovalVerifier: org.mobileagent.v2.app.tool.approval.OneTimeHighRiskApprovalVerifier? = null,
        ): MarsToolRuntime {
            val registry = ToolRegistry()
            UiControlTools.register(registry, ports.ui)
            PerceptionQueryTools.register(registry, ports.perception)
            ExternalDiagTools.register(registry, ports.externalDiag)
            TaskStateTools.register(registry, TaskStateToolDependencies(ports.taskState, ports.orderAuditLedger, ports.orderOfflineReplay))
            ports.executionTools?.register(registry)
            return MarsToolRuntime(registry, ToolPipeline(registry, policy, audit, highRiskApprovalVerifier = highRiskApprovalVerifier), ports.taskState)
        }
    }
}

object WorkstationToolCatalog {
    private val registry by lazy {
        ToolRegistry().also { target ->
            (UnifiedToolCatalog.listByDomain(ToolCatalogDomain.WORKSTATION) +
                UnifiedToolCatalog.listByDomain(ToolCatalogDomain.CORE_RUNTIME)).forEach { descriptor ->
                val spec = descriptor.toToolSpec()
                target.register(spec) { _, _, _ ->
                    ToolResult(
                        false,
                        spec.name,
                        spec.category,
                        "Workstation adapter is not bound",
                        errorCode = ToolErrorCode.INTERNAL_ERROR,
                    )
                }
            }
        }
    }

    fun listSpecs(): List<ToolSpec> = registry.listSpecs()
    fun exportOpenAiToolsJson(): String = registry.exportOpenAiToolsJson()
}
