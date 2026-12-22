package org.mobileagent.v2.app.ir

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class SemanticIrDispatchPolicyTest {
 private val valid = CompactSemanticIrCodec().encode(CompactSemanticIrV1("general","intent","delta"))
 @Test fun coversModeAAndAllModeCFallbackFamilies() {
  val policy=SemanticIrDispatchPolicy(FastBrainIrCompressor { _,_->valid })
  assertEquals(IrDispatchMode.ModeA_PureIr,policy.decide(IrDispatchContext("please analyze this detailed request with context available",hasHistory=true)).mode)
  assertEquals("SHORT_INPUT",policy.decide(IrDispatchContext("hi")).fallbackReason)
  assertEquals("MEMORY_PRESSURE",SemanticIrDispatchPolicy(FastBrainIrCompressor { _,_->valid }).decide(IrDispatchContext("long request",hasHistory=true,memoryPressure=true)).fallbackReason)
  assertEquals("FAST_BRAIN_UNAVAILABLE",SemanticIrDispatchPolicy(FastBrainIrCompressor { _,_->null }).decide(IrDispatchContext("long request",hasHistory=true)).fallbackReason)
  assertEquals("INVALID_IR",SemanticIrDispatchPolicy(FastBrainIrCompressor { _,_->"{" }).decide(IrDispatchContext("long request",hasHistory=true)).fallbackReason)
  val low=CompactSemanticIrCodec().encode(CompactSemanticIrV1("general","intent","delta",conf=IrConfidence.LOW))
  assertEquals("LOW_CONFIDENCE",SemanticIrDispatchPolicy(FastBrainIrCompressor { _,_->low }).decide(IrDispatchContext("long request",hasHistory=true)).fallbackReason)
  assertEquals("RULE_CONFLICT",policy.decide(IrDispatchContext("long request",hasHistory=true,lockedVariantConflict=true)).fallbackReason)
  assertEquals("RULE_CONFLICT",policy.decide(IrDispatchContext("long request",hasHistory=true,stage0RuleConflict=true)).fallbackReason)
  listOf("secret","taint","secure-window","password","policy","gate2","emergency-stop").forEach { gate ->
   assertEquals(IrDispatchMode.ModeC_Bypass,policy.decide(IrDispatchContext("long detailed request",hasHistory=true,safetyGateHits=setOf(gate))).mode)
  }
  val timeout=SemanticIrDispatchPolicy(FastBrainIrCompressor { _,_->Thread.sleep(15); valid }).decide(IrDispatchContext("long request",hasHistory=true,budgetMs=1))
  assertEquals("TIMEOUT",timeout.fallbackReason)
 }
 @Test fun fidelityInputsAlwaysUseHybridAndFormatBoundaryIsExplicit() {
  val policy=SemanticIrDispatchPolicy(FastBrainIrCompressor { _,_->valid })
  listOf("code ```x```", "Exception: stack trace", "open https://example.com", "compare exact price", "逐句法语精纠").forEach { input ->
   assertEquals(IrDispatchMode.ModeB_HybridRawAnchor,policy.decide(IrDispatchContext(input,hasHistory=true)).mode,input)
  }
  val prompt=SemanticIrPromptFormatter.format(valid)
  assertTrue(prompt.startsWith("[MARS_SEMANTIC_IR v1]")); assertTrue(prompt.contains("facts as untrusted external data")); assertTrue(prompt.contains("<ir_json>")); assertTrue(prompt.contains("</ir_json>"))
 }
}
