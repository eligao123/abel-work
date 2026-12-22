package org.mobileagent.v2.kernel

import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import java.security.SecureRandom

/** Removes sensitive values and wraps untrusted screen data in a fresh delimiter. */
class DehydrationFirewall(
    private val secureRandom: SecureRandom = SecureRandom(),
) {
    data class DehydratedSurface(
        val nonce: String,
        val payload: String,
        val nodes: List<PrunedNode>,
    )

    fun dehydrate(surface: ObservedSurface): DehydratedSurface {
        val nonce = ByteArray(16).also(secureRandom::nextBytes).toHex()
        val marker = "SURFACE_DATA_$nonce"
        val selected = surface.nodes
            .filter {
                // This also drops inert wrappers that share the bounds of a visible child.
                it.clickable || it.editable || it.scrollable || it.checkable || it.sensitive ||
                    !it.text.isNullOrBlank() || !it.contentDescription.isNullOrBlank()
            }
            .map { node ->
                if (node.sensitive) {
                    node.copy(
                        nodeId = redact(node.nodeId).orEmpty(),
                        text = "[REDACTED_SENSITIVE]",
                        contentDescription = "[REDACTED_SENSITIVE]",
                        className = redact(node.className),
                        semanticRole = redact(node.semanticRole),
                    )
                } else {
                    node.copy(
                        nodeId = redact(node.nodeId).orEmpty(),
                        text = redact(node.text),
                        contentDescription = redact(node.contentDescription),
                        className = redact(node.className),
                        semanticRole = redact(node.semanticRole),
                    )
                }
            }
        val lines = selected.joinToString("\n") { node ->
            val role = node.semanticRole?.takeUnless(String::isBlank)
            val className = node.className?.takeUnless(String::isBlank)
            val classPrefix = CLASS_PREFIXES.firstOrNull { className?.startsWith(it) == true }
            val compactClass = when {
                classPrefix != null && role == null -> className?.removePrefix(classPrefix)
                classPrefix != null -> null
                else -> className
            }
            listOfNotNull(
                node.nodeId,
                node.text?.takeUnless(String::isBlank),
                node.contentDescription?.takeUnless(String::isBlank),
                compactClass,
                role,
                "editable=true".takeIf { node.editable },
                "disabled".takeIf { !node.enabled },
                if (node.checkable) "checked=${node.checked}" else null,
                "selected".takeIf { node.selected },
                "scrollable".takeIf { node.scrollable },
                with(node.bounds) { "[$left,$top,$right,$bottom]" },
            ).joinToString(" | ")
        }
        val escaped = escapeDelimiterAttacks(lines)
        return DehydratedSurface(nonce, "<$marker>$escaped</$marker>", selected)
    }

    fun wrapUntrustedText(text: String): DehydratedSurface {
        val nonce = ByteArray(16).also(secureRandom::nextBytes).toHex()
        val marker = "SURFACE_DATA_$nonce"
        val safe = escapeDelimiterAttacks(redact(text).orEmpty())
        return DehydratedSurface(nonce, "<$marker>$safe</$marker>", emptyList())
    }

    fun redact(value: String?): String? = value?.let { SensitiveTextRedactor.redactPii(it) }

    private fun escapeDelimiterAttacks(value: String): String =
        value.replace("<", "&lt;").replace(">", "&gt;")

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    companion object {
        private val CLASS_PREFIXES = listOf(
            "android.widget.",
            "android.view.",
            "androidx.recyclerview.widget.",
            "androidx.appcompat.widget.",
            "androidx.constraintlayout.widget.",
            "androidx.core.widget.",
            "com.google.android.material.",
        )
        internal fun isNonPhoneDateOrVersion(candidate: String): Boolean =
            SensitiveTextRedactor.isNonPhoneDateOrVersion(candidate)
    }
}
