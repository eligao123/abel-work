package org.mobileagent.v2.app.ir

import org.mobileagent.v2.app.variant.VariantSecretGuard
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.StrictJsonCodec

data class IrTrimResult(val value: CompactSemanticIrV1?, val json: String?, val trimmed: Boolean, val failure: String? = null)
class CompactSemanticIrCodec(private val scanner: Gate1TaintScanner = Gate1TaintScanner(), private val maxChars: Int = 1_000) {
    private val codec = StrictJsonCodec(maxDepth=16,rejectDuplicateKeys=true,rejectUnescapedControls=true)
    private val keys=setOf("v","var","intent","delta","ctx","facts","mem","ask","fmt","conf","raw_req")
    fun encode(ir: CompactSemanticIrV1): String {
        require(ir.v==1 && ir.delta.isNotBlank())
        return StrictJsonCodec.encode(toMap(ir))
    }
    fun decode(json: String): CompactSemanticIrV1 {
        require(json.length <= maxChars * 8) { "IR input exceeds limit" }
        val m=codec.parseObject(json); require(m.keys==m.keys.intersect(keys)) { "unknown IR field" }; require(m.keys.containsAll(setOf("v","var","intent","delta","ctx","facts","mem","fmt","conf")))
        fun text(k:String, limit:Int):String { val x=m[k] as? String ?: error("$k must be string"); require(x.length<=limit); return x }
        val v=(m["v"] as? StrictJsonCodec.JsonNumber)?.asIntOrNull() ?: error("invalid v")
        require(v==1)
        val facts=(m["facts"] as? List<*>)?.map { x -> val f=x as? Map<*,*> ?: error("fact must be object"); require(f.keys.all { it in setOf("source","text","key") }); IrFact(IrFactSource.valueOf(f["source"] as String), (f["text"] as String).also { require(it.length<=256) }, f["key"] as? String) } ?: error("facts must be array")
        val ir=CompactSemanticIrV1(text("var",48),text("intent",120),text("delta",600),(m["ctx"] as? List<*>)?.map { (it as String).also { s->require(s.length<=300) } }?:error("ctx must be array"),facts,(m["mem"] as? List<*>)?.map { (it as String).also { s->require(s.length<=200) } }?:error("mem must be array"),(m["ask"] as? String)?.also { require(it.length<=160) },IrOutputFormat.valueOf(text("fmt",24)),IrConfidence.valueOf(text("conf",24)),m["raw_req"] as? String,v)
        require(ir.delta.isNotBlank())
        val encoded=encode(ir)
        require(!VariantSecretGuard.containsSecret(encoded) && !listOf(ir.variant,ir.intent,ir.delta,*ir.ctx.toTypedArray(),*ir.facts.map { it.text }.toTypedArray(),*ir.mem.toTypedArray(),ir.ask.orEmpty(),ir.rawReq.orEmpty()).any { scanner.scanRawText(it).terminalReason!=null }) { "IR safety validation failed" }
        return ir
    }
    fun trimToBudget(input: CompactSemanticIrV1): IrTrimResult {
        var x=input; var changed=false
        fun fits()=runCatching { encode(x).length<=maxChars }.getOrDefault(false)
        while(!fits() && x.ctx.isNotEmpty()) { x=x.copy(ctx=x.ctx.drop(1)); changed=true }
        if(!fits() && x.mem.size>2) { x=x.copy(mem=x.mem.take(2)); changed=true }
        while(!fits() && x.facts.any { it.source==IrFactSource.SCREEN }) { val i=x.facts.indexOfLast { it.source==IrFactSource.SCREEN }; x=x.copy(facts=x.facts.filterIndexed { n,_->n!=i }); changed=true }
        while(!fits() && x.facts.isNotEmpty()) {
            val candidates=x.facts.indices.filter { x.facts[it].source!=IrFactSource.TOOL && x.facts[it].key==null }
            if(candidates.isNotEmpty()) { val i=candidates.last(); x=x.copy(facts=x.facts.filterIndexed { n,_->n!=i }); changed=true }
            else { val i=x.facts.indexOfLast { it.text.length>64 }; if(i<0) break; x=x.copy(facts=x.facts.mapIndexed { n,f->if(n==i) f.copy(text=f.text.take(64)) else f }); changed=true }
        }
        return if(fits()) IrTrimResult(x,encode(x),changed) else IrTrimResult(null,null,changed,"CORE_SKELETON_OVER_BUDGET")
    }
    private fun toMap(x:CompactSemanticIrV1)=linkedMapOf<String,Any?>("v" to x.v,"var" to x.variant,"intent" to x.intent,"delta" to x.delta,"ctx" to x.ctx,"facts" to x.facts.map { buildMap { put("source",it.source.name); put("text",it.text); it.key?.let { k->put("key",k) } } },"mem" to x.mem,"ask" to x.ask,"fmt" to x.fmt.name,"conf" to x.conf.name,"raw_req" to x.rawReq)
}
