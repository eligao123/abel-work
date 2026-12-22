package org.mobileagent.v2.app.screen

import org.mobileagent.v2.app.variant.VariantSecretGuard
import org.mobileagent.v2.kernel.Gate1TaintScanner

data class StitchedScreenRepresentation(
    val packageName: String,
    val screenCount: Int,
    val deduplicatedLines: Int,
    val truncated: Boolean,
    val taintFiltered: Boolean,
    val pseudoJsx: String,
)

/**
 * Deduplicates and stitches 2..4 sequential accessibility representations captured while scrolling
 * a long page, enforcing single-package isolation, secret redaction, and Gate 1 taint filtering.
 */
object MultiScreenStitcher {
    const val MAX_SCREENS = 4
    const val MAX_TOTAL_CHARS = 8_000

    fun stitch(captures: List<ScreenRepresentation>): StitchedScreenRepresentation? {
        if (captures.isEmpty()) return null
        val anchorPkg = captures.first().packageName.trim()
        if (anchorPkg.isEmpty()) return null

        val matchingFrames = captures
            .asSequence()
            .filter { it.packageName.trim() == anchorPkg }
            .take(MAX_SCREENS)
            .toList()
        if (matchingFrames.isEmpty()) return null

        val seenLines = LinkedHashSet<String>()
        val mergedLines = mutableListOf<String>()
        var deduplicatedLines = 0
        var taintFiltered = false
        var charTruncated = false

        for ((frameIdx, frame) in matchingFrames.withIndex()) {
            val frameLines = frame.pseudoJsx.lineSequence()
                .map { it.trimEnd() }
                .filter { it.isNotBlank() }
                .toList()
            val frameMerged = mutableListOf<String>()
            for (line in frameLines) {
                if (Gate1TaintScanner.containsTaint(line)) {
                    taintFiltered = true
                    continue
                }
                val safeLine = VariantSecretGuard.redact(line)
                if (!seenLines.add(safeLine)) {
                    deduplicatedLines++
                    continue
                }
                frameMerged += safeLine
            }
            if (frameMerged.isNotEmpty()) {
                if (frameIdx > 0) mergedLines += "<!-- screen ${frameIdx + 1} -->"
                mergedLines.addAll(frameMerged)
            }
        }

        val builder = StringBuilder()
        for (line in mergedLines) {
            val nextLen = builder.length + (if (builder.isEmpty()) 0 else 1) + line.length
            if (nextLen > MAX_TOTAL_CHARS) {
                charTruncated = true
                break
            }
            if (builder.isNotEmpty()) builder.append('\n')
            builder.append(line)
        }

        return StitchedScreenRepresentation(
            packageName = anchorPkg,
            screenCount = matchingFrames.size,
            deduplicatedLines = deduplicatedLines,
            truncated = charTruncated || matchingFrames.any { it.truncated } || captures.size > MAX_SCREENS,
            taintFiltered = taintFiltered,
            pseudoJsx = builder.toString(),
        )
    }
}
