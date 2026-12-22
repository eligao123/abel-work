package org.mobileagent.v2.app.tool

import org.mobileagent.v2.app.cloud.CanonicalJsonSerializer
import java.security.MessageDigest

class ToolRegistry {
    private val lock = Any()
    private val tools = linkedMapOf<String, RegisteredTool>()

    fun register(spec: ToolSpec, handler: ToolHandler) = synchronized(lock) {
        require(spec.name !in tools) { "Tool already registered: ${spec.name}" }
        tools[spec.name] = RegisteredTool(spec, handler)
    }

    fun registerOrReplace(spec: ToolSpec, handler: ToolHandler) = synchronized(lock) {
        tools[spec.name] = RegisteredTool(spec, handler)
    }

    fun registerAll(tools: Iterable<RegisteredTool>) = synchronized(lock) {
        tools.forEach { registered ->
            require(registered.spec.name !in this.tools) { "Tool already registered: ${registered.spec.name}" }
            this.tools[registered.spec.name] = registered
        }
    }

    fun get(name: String): RegisteredTool? = synchronized(lock) { tools[name] }
    fun getSpec(name: String): ToolSpec? = get(name)?.spec
    fun contains(name: String): Boolean = synchronized(lock) { name in tools }
    fun size(): Int = synchronized(lock) { tools.size }

    fun listSpecs(category: ToolCategory? = null): List<ToolSpec> = synchronized(lock) {
        tools.values.asSequence().map { it.spec }.filter { category == null || it.category == category }
            .sortedWith(compareBy<ToolSpec>({ it.category.ordinal }, { it.name })).toList()
    }

    fun listToolNames(category: ToolCategory? = null): List<String> = listSpecs(category).map { it.name }
    fun exportOpenAiToolsJson(category: ToolCategory? = null, filter: (ToolSpec) -> Boolean = { true }): String =
        CanonicalJsonSerializer.encode(listSpecs(category).filter(filter).map { it.toOpenAiFunctionMap() })
    fun exportVoiceToolSpecs(filter: (ToolSpec) -> Boolean = { true }) = listSpecs().filter(filter).map(ToolSpec::toVoiceToolSpec)
    fun exportCompactPromptIndex(category: ToolCategory? = null): String = listSpecs(category).joinToString("\n") { "${it.name}: ${it.description}" }
    fun schemaDigestSha256(category: ToolCategory? = null): String = MessageDigest.getInstance("SHA-256")
        .digest(exportOpenAiToolsJson(category).toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
