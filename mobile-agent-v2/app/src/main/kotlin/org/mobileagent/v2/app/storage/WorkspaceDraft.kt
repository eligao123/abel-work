package org.mobileagent.v2.app.storage

import java.util.Locale

internal data class WorkspaceDraft(val fileName: String, val text: String) {
    companion object {
        private val fence = Regex(""" {0,3}(`{3,}|~{3,})[ \t]*(.*)""")
        private val extensionByLanguage = mapOf(
            "bash" to "sh", "shell" to "sh", "sh" to "sh", "zsh" to "zsh", "powershell" to "ps1",
            "python" to "py", "py" to "py", "javascript" to "js", "js" to "js", "typescript" to "ts", "ts" to "ts",
            "kotlin" to "kt", "kt" to "kt", "java" to "java", "rust" to "rs", "go" to "go",
            "c" to "c", "cpp" to "cpp", "c++" to "cpp", "csharp" to "cs", "swift" to "swift",
            "rb" to "rb", "ruby" to "rb", "php" to "php", "sql" to "sql",
            "html" to "html", "css" to "css", "xml" to "xml", "json" to "json", "yaml" to "yaml", "yml" to "yaml",
            "toml" to "toml", "csv" to "csv", "markdown" to "md", "md" to "md",
        )

        fun fromReply(text: String, name: String): List<WorkspaceDraft> = buildList {
            val lines = text.lines()
            var index = 0
            while (index < lines.size) {
                val opening = fence.matchEntire(lines[index++]) ?: continue
                val marker = opening.groupValues[1]
                val info = opening.groupValues[2].trim()
                val start = index
                while (index < lines.size && !closesFence(lines[index], marker)) index++
                if (index == lines.size) break
                if (index > start) {
                    val language = info.takeWhile { !it.isWhitespace() }.lowercase(Locale.ROOT)
                    val extension = extensionByLanguage[language] ?: "txt"
                    val body = lines.subList(start, index).joinToString("\n", postfix = "\n")
                    add(WorkspaceDraft("$name-$size.$extension", body))
                }
                index++
            }
            add(WorkspaceDraft("$name.md", text))
        }

        private fun closesFence(line: String, opening: String): Boolean {
            val closing = fence.matchEntire(line) ?: return false
            val marker = closing.groupValues[1]
            return marker.first() == opening.first() && marker.length >= opening.length &&
                closing.groupValues[2].isBlank()
        }
    }
}
