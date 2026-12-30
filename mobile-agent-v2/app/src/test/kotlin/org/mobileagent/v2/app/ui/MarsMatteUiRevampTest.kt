package org.mobileagent.v2.app.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.CheckoutSummaryHighlighter
import org.mobileagent.v2.app.ElderCareLayoutPolicy
import org.mobileagent.v2.app.MarsExperienceMode
import org.mobileagent.v2.app.Mode1OverlayControls
import org.mobileagent.v2.app.ui.composer.ComposerLayout
import org.mobileagent.v2.app.ui.composer.ComposerMiniBadge
import org.mobileagent.v2.app.ui.composer.ComposerMiniBadgeKind
import org.mobileagent.v2.app.ui.composer.ComposerMiniBadgePolicy
import org.mobileagent.v2.app.ui.composer.ComposerMode
import org.mobileagent.v2.app.ui.composer.SlashTriggerDetector
import org.mobileagent.v2.app.ui.edge.EdgeHandleStepFormatter
import org.mobileagent.v2.app.ui.edge.EdgeVoiceEstopIndicator
import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsMatteLevel
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsThemeMode
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.app.ui.theme.MarsType
import org.mobileagent.v2.app.ui.widget.MarsWorkbenchLayout
import org.mobileagent.v2.app.voice.VoiceEstopBadgeState
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.util.zip.InflaterInputStream
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.ceil
import kotlin.math.floor

class MarsMatteUiRevampTest {
    @Test
    fun titleTypeIsLargerThanBodyType() {
        assertEquals(16f, MarsType.TITLE_SP)
        assertTrue(MarsType.TITLE_SP > MarsType.BODY_SP)
    }

    @Test
    fun themeSwitchingResolvesBasaltSandstoneAndWarmNightPalettes() {
        val dark = MarsThemeTokens.EYE_CARE_DARK
        val warm = MarsThemeTokens.EYE_CARE_DARK_WARM
        val light = MarsThemeTokens.EYE_CARE_LIGHT

        assertEquals(dark, MarsThemeTokens.resolve(MarsThemeMode.FOLLOW_SYSTEM, systemIsNight = true))
        assertEquals(light, MarsThemeTokens.resolve(MarsThemeMode.FOLLOW_SYSTEM, systemIsNight = false))
        assertEquals(warm, MarsThemeTokens.resolve(MarsThemeMode.FOLLOW_SYSTEM, systemIsNight = true, warmNightText = true))
        assertEquals(dark, MarsThemeTokens.resolve(MarsThemeMode.EYE_CARE_DARK, systemIsNight = false))
        assertEquals(warm, MarsThemeTokens.resolve(MarsThemeMode.EYE_CARE_DARK, systemIsNight = false, warmNightText = true))
        assertEquals(light, MarsThemeTokens.resolve(MarsThemeMode.EYE_CARE_LIGHT, systemIsNight = true, warmNightText = true))
        assertTrue(dark.isDark)
        assertTrue(warm.isDark)
        assertFalse(light.isDark)

        for (palette in listOf(dark, warm)) {
            assertHex("#141413", palette.bgCanvas)
            assertHex("#1E1E1C", palette.bgSurface)
            assertHex("#292927", palette.surfaceContainer)
            assertHex("#F2F2EF", palette.accentPrimary)
            assertHex("#6FB889", palette.accentSuccess)
            assertHex("#E07272", palette.accentDanger)
        }
        assertHex("#F2F2EF", dark.textPrimary)
        assertHex("#E5E5E2", warm.textPrimary)
        assertHex("#F7F7F5", light.bgCanvas)
        assertHex("#EFEFED", light.bgSurface)
        assertHex("#E5E5E2", light.surfaceContainer)
        assertHex("#181817", light.accentPrimary)
        assertHex("#5C5C58", light.accentSecondary)
        assertHex("#2E7D4F", light.accentSuccess)
        assertHex("#C63B3B", light.accentDanger)
        assertEquals(
            listOf("#91918C", "#63635F", "#3A3A38"),
            MarsThemeTokens.MARS_ATMOSPHERE_GRADIENT.map(MarsColorMath::toHex),
        )

        for (palette in listOf(dark, warm, light)) {
            assertEquals(MarsThemeTokens.MARS_ATMOSPHERE_GRADIENT, palette.atmosphereGradient)
            for (surface in palette.surfaces()) {
                assertContrast(palette.accentSecondary, surface, minimum = 3.0)
                assertContrast(palette.inkSecondary, surface, minimum = 4.5)
            }
            assertContrast(palette.onFill, palette.accentPrimary, minimum = 4.5)
        }
    }

    @Test
    fun matteCardsWidenStrokeAndDropBevelInHighContrastContexts() {
        for (palette in listOf(MarsThemeTokens.EYE_CARE_DARK, MarsThemeTokens.EYE_CARE_LIGHT)) {
            val standard = MarsMatteSurfacePolicy.resolve(palette)
            val reduced = MarsMatteSurfacePolicy.resolve(palette, reducedMotion = true)
            val care = MarsMatteSurfacePolicy.resolve(palette, elderCare = true)
            val overlay = MarsMatteSurfacePolicy.resolve(palette, thirdPartyOverlay = true)
            val combined = MarsMatteSurfacePolicy.resolve(
                palette, reducedMotion = true, elderCare = true, thirdPartyOverlay = true,
            )

            assertEquals(MarsMatteLevel.STANDARD, standard.level)
            assertEquals(0.85f, standard.strokeWidthDp)
            assertTrue(standard.topBevelAlpha > 0)
            assertTrue(standard.allowAtmosphericPulse)
            for ((spec, strokeWidth) in listOf(reduced to 1.0f, care to 1.25f, overlay to 1.25f, combined to 1.25f)) {
                assertEquals(MarsMatteLevel.DEGRADED_HIGH_CONTRAST, spec.level)
                assertEquals(strokeWidth, spec.strokeWidthDp)
                assertEquals(0, spec.topBevelAlpha)
            }
            for (spec in listOf(standard, reduced, care, overlay, combined)) {
                assertEquals(255, spec.surfaceAlpha)
                assertEquals(255, MarsColorMath.alpha(spec.surfaceColor))
            }
            assertFalse(reduced.allowAtmosphericPulse)
            assertFalse(care.allowAtmosphericPulse)
            assertFalse(overlay.allowAtmosphericPulse)
            assertFalse(combined.allowAtmosphericPulse)
        }
    }

    @Test
    fun composerBadgesReflectActiveSettingsAndClearOnRevert() {
        val plan = ComposerMiniBadge(ComposerMiniBadgeKind.PLAN_FIRST, "✓ 先出计划 ×")
        val auto = ComposerMiniBadge(ComposerMiniBadgeKind.AUTONOMY_AUTO, "自动 ×", atmosphericStroke = true)
        val full = ComposerMiniBadge(ComposerMiniBadgeKind.AUTONOMY_FULL, "全自动 ×", dangerTone = true)
        val thinking = ComposerMiniBadge(ComposerMiniBadgeKind.THINKING_MODE, "深度思考 ×")

        assertTrue(badges().isEmpty())
        assertEquals(listOf(plan, auto, thinking), badges(planFirst = true, autonomyLabel = auto.label, nonDefaultThinking = true))
        assertEquals(
            listOf(plan, full, thinking),
            badges(planFirst = true, autonomyLabel = full.label, autonomyWarning = true, nonDefaultThinking = true),
        )
        assertEquals(listOf(auto, thinking), badges(autonomyLabel = auto.label, nonDefaultThinking = true))
        assertEquals(listOf(plan, thinking), badges(planFirst = true, nonDefaultThinking = true))
        assertEquals(listOf(plan, auto), badges(planFirst = true, autonomyLabel = auto.label))
        assertEquals(listOf(plan, auto), badges(planFirst = true, autonomyLabel = auto.label, nonDefaultThinking = true, elderCare = true))
        for (mode in ComposerMode.entries - ComposerMode.TYPING) {
            assertTrue(badges(planFirst = true, autonomyLabel = auto.label, nonDefaultThinking = true, mode = mode).isEmpty())
        }
    }

    @Test
    fun slashOpensQuickActionsOnlyOnDirectTypingIntoAnEmptyDraft() {
        val typing = ComposerMode.TYPING
        assertTrue(SlashTriggerDetector.shouldTrigger("", "/", typing, programmaticUpdate = false))
        assertFalse(SlashTriggerDetector.shouldTrigger("", "/", typing, programmaticUpdate = true))
        assertFalse(SlashTriggerDetector.shouldTrigger("/", "/deep", typing, programmaticUpdate = false))
        assertFalse(SlashTriggerDetector.shouldTrigger("/deep", "/", typing, programmaticUpdate = false))
        assertFalse(SlashTriggerDetector.shouldTrigger("hello", "hello/", typing, programmaticUpdate = false))
        assertFalse(SlashTriggerDetector.shouldTrigger("", "/deep", typing, programmaticUpdate = false))
        for (mode in ComposerMode.entries - typing) {
            assertFalse(SlashTriggerDetector.shouldTrigger("", "/", mode, programmaticUpdate = false))
        }
    }

    @Test
    fun elderCareStacksActionsAndKeepsTouchTargetsAt320DpWithLargeText() {
        val screenWidthDp = 320f
        // The home column reserves 12dp on either side before measuring the action row.
        val quickActionWidthDp = screenWidthDp - 24f
        for (fontScale in listOf(1.5f, 2.0f)) {
            assertTrue(ElderCareLayoutPolicy.shouldStackQuickActionRow(quickActionWidthDp, fontScale))
            assertFalse(ElderCareLayoutPolicy.shouldStackQuickActionRow(screenWidthDp, fontScale))
            assertTrue(ElderCareLayoutPolicy.resolveButtonMinHeightDp(elderCare = true, fontScale = fontScale) >= 56)
        }
        assertFalse(ElderCareLayoutPolicy.shouldStackQuickActionRow(quickActionWidthDp, fontScale = 1.49f))
        assertTrue(ElderCareLayoutPolicy.MIN_TOUCH_DP >= 52)

        val composer = ComposerLayout(elderCare = true)
        val stopGapDp = 8
        assertTrue(composer.touchDp >= 52)
        assertTrue(composer.stackTypingActions(contentWidthDp = screenWidthDp, stopGapDp = stopGapDp))
        val composerThresholdDp = (ComposerLayout.MIN_EDITOR_WIDTH_DP + 3 * composer.touchDp + stopGapDp).toFloat()
        assertTrue(composer.stackTypingActions(contentWidthDp = composerThresholdDp - 1, stopGapDp = stopGapDp))
        assertFalse(composer.stackTypingActions(contentWidthDp = composerThresholdDp, stopGapDp = stopGapDp))

        val workbenchTouchDp = MarsWorkbenchLayout.touchHeightDp(elderCare = true)
        val statusMarginDp = MarsWorkbenchLayout.statusCapsuleMargin(workbenchTouchDp, MarsWorkbenchLayout.TOP_BAR_GAP_DP)
        assertTrue(workbenchTouchDp >= 52)
        assertTrue(screenWidthDp - 2 * statusMarginDp >= workbenchTouchDp)

        val overlay = Mode1OverlayControls(MarsExperienceMode.ELDER_CARE)
        assertTrue(overlay.elderCare)
        assertTrue(overlay.minTouchDp >= 52)
        assertTrue(overlay.actionTextSp >= 23f)
    }

    @Test
    fun edgeHandleShowsCompactStepAndVoiceStopReadiness() {
        assertEquals("S3", EdgeHandleStepFormatter.compactStepTag("当前 S3 · 提交订单"))
        assertEquals("S8", EdgeHandleStepFormatter.compactStepTag("S8 · 6/10"))
        assertNull(EdgeHandleStepFormatter.compactStepTag("  "))

        for (palette in listOf(MarsThemeTokens.EYE_CARE_DARK, MarsThemeTokens.EYE_CARE_LIGHT)) {
            assertEquals(palette.accentSuccess, EdgeVoiceEstopIndicator.dotColor(palette, VoiceEstopBadgeState.ARMED_READY))
            assertEquals(palette.textHint, EdgeVoiceEstopIndicator.dotColor(palette, VoiceEstopBadgeState.DEGRADED_OFFLINE))
            assertNull(EdgeVoiceEstopIndicator.dotColor(palette, VoiceEstopBadgeState.DISARMED))
        }
    }

    @Test
    fun checkoutHighlightsPayableAmountsInS8Summary() {
        val summary = "S8 · 核对订单\n优惠券：满30减5\n实付金额：¥1,234.50元\n备用报价 ¥39.80"
        val ranges = CheckoutSummaryHighlighter.findPayableAmountRanges(summary)
        assertEquals(listOf("实付金额：¥1,234.50元", "¥39.80"), ranges.map { summary.substring(it) })
        assertTrue(CheckoutSummaryHighlighter.findPayableAmountRanges("优惠券：满30减5").isEmpty())
    }

    @Test
    fun adaptiveIconLayersKeepTheMarkInsideTheSafeZone() {
        val resDir = locateResDir()
        val foregroundColors = mutableSetOf<Int>()
        for (layer in listOf("foreground", "monochrome")) {
            val file = resDir.resolve("mipmap-xxxhdpi/ic_launcher_$layer.png")
            val image = readRgbaPng(file)
            assertEquals(432, image.width, file.path)
            assertEquals(432, image.height, file.path)
            // Adaptive icon safe zone: centered 66dp x 66dp inside the 108dp viewport (21..87).
            val safeX = ceil(image.width * 21.0 / 108.0).toInt() until floor(image.width * 87.0 / 108.0).toInt()
            val safeY = ceil(image.height * 21.0 / 108.0).toInt() until floor(image.height * 87.0 / 108.0).toInt()
            for (y in 0 until image.height) {
                for (x in 0 until image.width) {
                    if (x !in safeX || y !in safeY) {
                        assertEquals(0, MarsColorMath.alpha(image.getRGB(x, y))) { "$layer alpha at ($x, $y)" }
                    }
                }
            }
            var opaquePixels = 0
            for (y in 0 until image.height) {
                for (x in 0 until image.width) {
                    val color = image.getRGB(x, y)
                    if (MarsColorMath.alpha(color) == 255) {
                        opaquePixels++
                        if (layer == "monochrome") {
                            assertEquals(MarsColorMath.withAlpha(0xF0EFEA, 255), color)
                        } else {
                            foregroundColors += color
                        }
                    }
                }
            }
            assertTrue(opaquePixels >= 1_200, "$layer must contain visible particle pixels")
        }
        val pureBlack = MarsColorMath.withAlpha(0x000000, 255)
        val pureWhite = MarsColorMath.withAlpha(0xFFFFFF, 255)
        assertFalse(pureBlack in foregroundColors, "foreground must not contain pure black")
        assertFalse(pureWhite in foregroundColors, "foreground must not contain pure white")
        assertTrue(
            foregroundColors.any { c ->
                val r = (c ushr 16) and 0xFF
                val g = (c ushr 8) and 0xFF
                val b = c and 0xFF
                r >= 0xDF && g >= 0xDD && b >= 0xD8
            },
            "foreground must contain warm ivory pillar pixels",
        )
        assertTrue(
            foregroundColors.any { c ->
                val r = (c ushr 16) and 0xFF
                val g = (c ushr 8) and 0xFF
                val b = c and 0xFF
                r >= 0xC0 && r > g && g > b
            },
            "foreground must contain warm amber core pixels",
        )
    }

    @Test
    fun adaptiveIconBackgroundParsesAndUsesBasaltAndTerracotta() {
        val file = locateResDir().resolve("drawable/ic_launcher_background.xml")
        val raw = file.readText()
        assertFalse(raw.contains("#000000", ignoreCase = true))
        assertFalse(raw.contains("#FFFFFF", ignoreCase = true))
        assertTrue(raw.contains("#141413", ignoreCase = true))
        assertTrue(raw.contains("#262623", ignoreCase = true))
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        assertEquals("layer-list", document.documentElement.tagName)
        assertEquals(2, document.getElementsByTagName("gradient").length)
    }

    private fun badges(
        planFirst: Boolean = false,
        autonomyLabel: String? = null,
        autonomyWarning: Boolean = false,
        nonDefaultThinking: Boolean = false,
        mode: ComposerMode = ComposerMode.TYPING,
        elderCare: Boolean = false,
    ): List<ComposerMiniBadge> = ComposerMiniBadgePolicy.resolve(
        planFirstEnabled = planFirst,
        autonomyBadgeLabel = autonomyLabel,
        autonomyWarningTone = autonomyWarning,
        thinkingModeLabel = "深度思考",
        isNonDefaultThinkingMode = nonDefaultThinking,
        composerMode = mode,
        elderCare = elderCare,
    )

    private fun assertHex(expected: String, color: Int) {
        assertEquals(expected, MarsColorMath.toHex(color))
    }

    private fun assertContrast(foreground: Int, background: Int, minimum: Double) {
        val ratio = MarsColorMath.contrastRatio(foreground, background)
        assertTrue(ratio >= minimum) {
            "${MarsColorMath.toHex(foreground)} on ${MarsColorMath.toHex(background)} has contrast $ratio, expected at least $minimum"
        }
    }

    private fun locateResDir(): File = listOf(
        File("src/main/res"),
        File("app/src/main/res"),
    ).first { it.isDirectory }

    private fun readRgbaPng(file: File): RgbaPng = DataInputStream(file.inputStream().buffered()).use { input ->
        require(input.readLong() == 0x89504E470D0A1A0AuL.toLong()) { "Invalid PNG signature: $file" }
        require(input.readInt() == 13) { "Invalid PNG header length: $file" }
        val chunkType = ByteArray(4)
        input.readFully(chunkType)
        require(chunkType.toString(Charsets.US_ASCII) == "IHDR") { "Missing PNG header: $file" }

        val width = input.readInt()
        val height = input.readInt()
        require(width > 0 && height > 0) { "Invalid PNG dimensions: $file" }
        require(input.readUnsignedByte() == 8 && input.readUnsignedByte() == 6) {
            "Expected 8-bit RGBA PNG: $file"
        }
        require(input.readUnsignedByte() == 0 && input.readUnsignedByte() == 0 && input.readUnsignedByte() == 0) {
            "Expected standard PNG compression and filters with no interlacing: $file"
        }
        input.readInt() // IHDR CRC

        val compressed = ByteArrayOutputStream()
        while (true) {
            val length = input.readInt()
            require(length >= 0) { "Invalid PNG chunk length: $file" }
            input.readFully(chunkType)
            val type = chunkType.toString(Charsets.US_ASCII)
            if (type == "IDAT") {
                val data = ByteArray(length)
                input.readFully(data)
                compressed.write(data)
            } else {
                require(input.skipBytes(length) == length) { "Truncated PNG chunk $type: $file" }
            }
            input.readInt() // Chunk CRC
            if (type == "IEND") break
        }

        val bytesPerPixel = 4
        val stride = Math.multiplyExact(width, bytesPerPixel)
        val pixels = ByteArray(Math.multiplyExact(stride, height))
        DataInputStream(InflaterInputStream(compressed.toByteArray().inputStream())).use { scanlines ->
            for (y in 0 until height) {
                val filter = scanlines.readUnsignedByte()
                val row = y * stride
                scanlines.readFully(pixels, row, stride)
                for (column in 0 until stride) {
                    val index = row + column
                    val left = if (column >= bytesPerPixel) pixels[index - bytesPerPixel].toInt() and 0xff else 0
                    val above = if (y > 0) pixels[index - stride].toInt() and 0xff else 0
                    val upperLeft = if (y > 0 && column >= bytesPerPixel) {
                        pixels[index - stride - bytesPerPixel].toInt() and 0xff
                    } else {
                        0
                    }
                    val predictor = when (filter) {
                        0 -> 0
                        1 -> left
                        2 -> above
                        3 -> (left + above) / 2
                        4 -> paethPredictor(left, above, upperLeft)
                        else -> error("Invalid PNG scanline filter $filter: $file")
                    }
                    pixels[index] = (pixels[index].toInt() + predictor).toByte()
                }
            }
            require(scanlines.read() == -1) { "Unexpected PNG scanline data: $file" }
        }
        RgbaPng(width, height, pixels)
    }

    private fun paethPredictor(left: Int, above: Int, upperLeft: Int): Int {
        val estimate = left + above - upperLeft
        val leftDistance = Math.abs(estimate - left)
        val aboveDistance = Math.abs(estimate - above)
        val upperLeftDistance = Math.abs(estimate - upperLeft)
        return when {
            leftDistance <= aboveDistance && leftDistance <= upperLeftDistance -> left
            aboveDistance <= upperLeftDistance -> above
            else -> upperLeft
        }
    }

    private class RgbaPng(val width: Int, val height: Int, private val pixels: ByteArray) {
        fun getRGB(x: Int, y: Int): Int {
            val offset = (y * width + x) * 4
            val red = pixels[offset].toInt() and 0xff
            val green = pixels[offset + 1].toInt() and 0xff
            val blue = pixels[offset + 2].toInt() and 0xff
            val alpha = pixels[offset + 3].toInt() and 0xff
            return (alpha shl 24) or (red shl 16) or (green shl 8) or blue
        }
    }
}
