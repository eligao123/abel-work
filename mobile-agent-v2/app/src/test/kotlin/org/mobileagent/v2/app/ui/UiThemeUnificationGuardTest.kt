package org.mobileagent.v2.app.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class UiThemeUnificationGuardTest {

    private fun mainSourceRoot(): File =
        sequenceOf(File("src/main/kotlin"), File("app/src/main/kotlin")).first(File::isDirectory)

    private fun readMainSource(relativePath: String): String = File(mainSourceRoot(), relativePath).readText()

    private fun assertNoMatches(fileLabel: String, text: String, pattern: Regex) {
        val hits = pattern.findAll(text).map { match ->
            val line = text.substring(0, match.range.first).count { it == '\n' } + 1
            "$fileLabel:$line=${match.value}"
        }.toList()
        assertEquals(emptyList<String>(), hits, "$fileLabel still has hardcoded UI color violations: $hits")
    }

    private fun repoRoot(): File? {
        var dir = File(".").absoluteFile
        while (true) {
            if (File(dir, ".git").exists()) return dir
            dir = dir.parentFile ?: return null
        }
    }

    @Test
    fun migratedLegacyPanelsHaveNoHardcodedColors() {
        val panels = listOf(
            "org/mobileagent/v2/app/terminal/WorkstationPanelView.kt",
            "org/mobileagent/v2/app/quant/QuantPanelView.kt",
            "org/mobileagent/v2/app/VoicePanelSection.kt",
            "org/mobileagent/v2/app/PriceCompareCardSection.kt",
            "org/mobileagent/v2/app/TaskPanels.kt",
        )
        val hardcodedColor = Regex("""Color\.parseColor|Color\.argb|Color\.rgb|0x[0-9a-fA-F]{8}""")
        for (panel in panels) {
            assertNoMatches(panel, readMainSource(panel), hardcodedColor)
        }
    }

    @Test
    fun disabledButtonsNeverUseTranslucentAlpha() {
        val targets = listOf(
            "org/mobileagent/v2/app/ui/memory/MemoryHubHandoffDialog.kt",
            "org/mobileagent/v2/app/ui/widget/MarsDualModeComposerView.kt",
        )
        val translucentDisabledAlpha = Regex("""0\.45f|0\.65f""")
        for (target in targets) {
            assertNoMatches(target, readMainSource(target), translucentDisabledAlpha)
        }
    }

    @Test
    fun mainKotlinSourcesHaveNoPureBlackOrWhiteOutsideFrozenVoiceprintEngine() {
        val root = mainSourceRoot()
        val pureBlackOrWhite = Regex(
            """Color\.(?:BLACK|WHITE)|0x(?:FF000000|FFFFFFFF)|#(?:000000|FFFFFF)""",
            RegexOption.IGNORE_CASE,
        )
        val offenders = mutableListOf<String>()
        root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { it.name != "VoiceprintParticleEngine.kt" }
            .forEach { file ->
                val text = file.readText()
                pureBlackOrWhite.findAll(text).forEach { match ->
                    val line = text.substring(0, match.range.first).count { it == '\n' } + 1
                    offenders += "${file.relativeTo(root).path}:$line=${match.value}"
                }
            }
        assertTrue(
            offenders.isEmpty(),
            "PURE_BW_NONE violated: $offenders",
        )
    }

    @Test
    fun mainKotlinSourcesHaveNoBareAlertDialogBuilderOutsideStyler() {
        val root = mainSourceRoot()
        val bareBuilder = Regex("""AlertDialog\.Builder\(""")
        val offenders = mutableListOf<String>()
        root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { it.name != "MarsLegacyPanelStyler.kt" }
            .forEach { file ->
                val text = file.readText()
                bareBuilder.findAll(text).forEach { match ->
                    val line = text.substring(0, match.range.first).count { it == '\n' } + 1
                    offenders += "${file.relativeTo(root).path}:$line"
                }
            }
        assertTrue(
            offenders.isEmpty(),
            "Bare AlertDialog.Builder( outside MarsLegacyPanelStyler.kt: $offenders",
        )
    }

    @Test
    fun abelHostdPageAlignsDualThemePaletteWhenPresent() {
        val page = repoRoot()?.resolve("pages/abel-hostd/index.html") ?: return
        if (!page.isFile) return

        val text = page.readText()
        val pureBlackOrWhite = Regex(
            """#(?:000000|FFFFFF|000|fff)(?![0-9a-fA-F])|rgb\(\s*(?:0\s*,\s*0\s*,\s*0|255\s*,\s*255\s*,\s*255)\s*\)""",
            RegexOption.IGNORE_CASE,
        )
        assertNoMatches("pages/abel-hostd/index.html", text, pureBlackOrWhite)
        assertNoMatches(
            "pages/abel-hostd/index.html",
            text,
            Regex("""rgba\s*\(""", RegexOption.IGNORE_CASE),
        )

        val requiredPaletteSlots = listOf(
            // EYE_CARE_LIGHT
            "#F7F7F5", "#EFEFED", "#E5E5E2", "#181817", "#5C5C58",
            "#D4D4D0", "#292927", "#F5F5F3", "#E1E1DE", "#CCCCC7", "#757570",
            // EYE_CARE_DARK
            "#141413", "#1E1E1C", "#F2F2EF", "#B3B3AE", "#343431",
            "#161615", "#262624", "#454542", "#8C8C87",
        )
        for (hex in requiredPaletteSlots) {
            assertTrue(
                text.contains(hex, ignoreCase = true),
                "pages/abel-hostd/index.html is missing palette slot $hex",
            )
        }
        val darkMediaIndex = text.indexOf("prefers-color-scheme: dark")
        assertTrue(darkMediaIndex >= 0, "pages/abel-hostd/index.html must include a dark color-scheme media block")
        assertTrue(
            text.indexOf("#141413") > darkMediaIndex,
            "pages/abel-hostd/index.html dark palette must live inside prefers-color-scheme: dark",
        )
        for (varName in listOf("--disabled-bg", "--disabled-line", "--disabled-ink")) {
            assertTrue(
                text.contains(varName),
                "pages/abel-hostd/index.html is missing $varName",
            )
        }
    }
}
