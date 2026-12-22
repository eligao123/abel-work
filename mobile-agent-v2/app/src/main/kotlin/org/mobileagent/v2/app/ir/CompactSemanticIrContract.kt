package org.mobileagent.v2.app.ir

enum class IrFactSource { TOOL, SCREEN, USER, MEMORY }
enum class IrConfidence { LOW, MEDIUM, HIGH }
enum class IrSlowAction { ANSWER, ASK, TOOL, STOP }
enum class IrOutputFormat { TEXT, MARKDOWN, JSON, FRENCH }
data class IrFact(val source: IrFactSource, val text: String, val key: String? = null)
data class CompactSemanticIrV1(
    val variant: String, val intent: String, val delta: String, val ctx: List<String> = emptyList(),
    val facts: List<IrFact> = emptyList(), val mem: List<String> = emptyList(), val ask: String? = null,
    val fmt: IrOutputFormat = IrOutputFormat.TEXT, val conf: IrConfidence = IrConfidence.MEDIUM,
    val rawReq: String? = null, val v: Int = 1,
)
