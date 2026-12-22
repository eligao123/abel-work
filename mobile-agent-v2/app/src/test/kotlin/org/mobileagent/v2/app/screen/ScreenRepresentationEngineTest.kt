package org.mobileagent.v2.app.screen

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.BuildConfig

class ScreenRepresentationEngineTest {

    private fun box(
        className: String = "android.widget.FrameLayout",
        packageName: String = "com.example.shop",
        visible: Boolean = true,
        bounds: ScreenBounds = ScreenBounds(0, 0, 1080, 200),
        children: List<ScreenNode> = emptyList(),
    ) = ScreenNode(
        packageName = packageName,
        className = className,
        visibleToUser = visible,
        bounds = bounds,
        children = children,
    )

    @Test
    fun compressesHierarchyPreservesStatesAndFiltersOwnPackageAndPasswords() {
        val tree = box(
            children = listOf(
                // Own package overlay must be stripped completely.
                ScreenNode(
                    packageName = BuildConfig.APPLICATION_ID,
                    className = "android.widget.TextView",
                    text = "Mars 悬浮按钮",
                    bounds = ScreenBounds(900, 300, 1080, 500),
                ),
                // Invisible subtree must be dropped.
                ScreenNode(
                    packageName = "com.example.shop",
                    className = "android.widget.TextView",
                    text = "不可见隐藏文案",
                    visibleToUser = false,
                    bounds = ScreenBounds(0, 0, 300, 80),
                ),
                // Redundant collapsible container wrapping a RecyclerView list.
                box(
                    children = listOf(
                        ScreenNode(
                            packageName = "com.example.shop",
                            className = "androidx.recyclerview.widget.RecyclerView",
                            scrollable = true,
                            bounds = ScreenBounds(0, 100, 1080, 1800),
                            children = listOf(
                                ScreenNode(
                                    packageName = "com.example.shop",
                                    className = "androidx.cardview.widget.CardView",
                                    clickable = true,
                                    bounds = ScreenBounds(24, 140, 1056, 480),
                                    children = listOf(
                                        ScreenNode(
                                            packageName = "com.example.shop",
                                            className = "android.widget.TextView",
                                            text = "Sony WH-1000XM5",
                                            bounds = ScreenBounds(40, 160, 700, 220),
                                        ),
                                        ScreenNode(
                                            packageName = "com.example.shop",
                                            className = "android.widget.Button",
                                            text = "立即购买",
                                            clickable = true,
                                            enabled = false,
                                            bounds = ScreenBounds(740, 160, 1020, 240),
                                        ),
                                        ScreenNode(
                                            packageName = "com.example.shop",
                                            className = "android.widget.CheckBox",
                                            text = "运费险",
                                            checkable = true,
                                            checked = true,
                                            bounds = ScreenBounds(40, 260, 300, 320),
                                        ),
                                        ScreenNode(
                                            packageName = "com.example.shop",
                                            className = "android.widget.TextView",
                                            text = "黑色",
                                            clickable = true,
                                            selected = true,
                                            bounds = ScreenBounds(40, 340, 200, 400),
                                        ),
                                    ),
                                ),
                            ),
                        ),
                    ),
                ),
                // Password input and sensitive PIN field must be redacted.
                ScreenNode(
                    packageName = "com.example.shop",
                    className = "android.widget.EditText",
                    editable = true,
                    password = true,
                    text = "SuperSecret123!",
                    bounds = ScreenBounds(40, 1820, 1040, 1920),
                ),
                ScreenNode(
                    packageName = "com.example.shop",
                    className = "android.widget.EditText",
                    viewIdResourceName = "com.example.shop:id/payment_pin_input",
                    editable = true,
                    password = false,
                    text = "654321",
                    bounds = ScreenBounds(40, 1940, 1040, 2040),
                ),
            ),
        )

        val rep = ScreenRepresentationEngine.buildRepresentation(tree, "com.example.shop", 1080, 2340)
        assertEquals("com.example.shop", rep.packageName)
        assertEquals(2, rep.passwordRedactedCount)
        assertFalse(rep.pseudoJsx.contains("Mars 悬浮按钮"))
        assertFalse(rep.pseudoJsx.contains("不可见隐藏文案"))
        assertFalse(rep.pseudoJsx.contains("SuperSecret123!"))
        assertFalse(rep.pseudoJsx.contains("654321"))
        assertTrue(rep.pseudoJsx.contains("<Screen app=\"com.example.shop\">"))
        assertTrue(rep.pseudoJsx.contains("<List scrollable=\"true\">"))
        assertTrue(rep.pseudoJsx.contains("<Card"))
        assertTrue(rep.pseudoJsx.contains("<Button enabled=\"false\">立即购买</Button>"))
        assertTrue(rep.pseudoJsx.contains("<Toggle checked=\"true\">运费险</Toggle>"))
        assertTrue(rep.pseudoJsx.contains("selected=\"true\""))
        assertTrue(rep.pseudoJsx.contains("[REDACTED]"))
        assertTrue(rep.pseudoJsx.endsWith("</Screen>"))
    }

    @Test
    fun truncatesOversizedTreesAroundBudgetAndKeepsValidClosingRootTag() {
        val manyItems = (1..120).map { idx ->
            ScreenNode(
                packageName = "com.example.news",
                className = "android.widget.TextView",
                text = "第 $idx 条长标题商品资讯内容，用来测试伪 JSX 压缩器在超长页面下的截断上限与闭合完整性",
                bounds = ScreenBounds(20, idx * 18, 1060, idx * 18 + 16),
            )
        }
        val root = box(packageName = "com.example.news", bounds = ScreenBounds(0, 0, 1080, 2340), children = manyItems)

        val rep = ScreenRepresentationEngine.buildRepresentation(root, "com.example.news", 1080, 2340)
        assertTrue(rep.truncated)
        assertTrue(rep.pseudoJsx.length <= ScreenRepresentationEngine.DEFAULT_MAX_JSX_CHARS)
        assertTrue(rep.pseudoJsx.endsWith("</Screen>"))
    }

    @Test
    fun visualDominanceHeuristicRoutesStructuredTextToJsxAndSparseOrVisualPagesToMultimodal() {
        // 1. Rich structured text page -> JSX_ONLY.
        val textRows = (1..10).map { i ->
            ScreenNode(
                packageName = "com.example.reader",
                className = "android.widget.TextView",
                text = "商品规格对比行 $i：含到手价与运费说明文本",
                bounds = ScreenBounds(24, i * 160, 1040, i * 160 + 120),
            )
        }
        val textPage = ScreenRepresentationEngine.buildRepresentation(
            root = box(packageName = "com.example.reader", bounds = ScreenBounds(0, 0, 1080, 2340), children = textRows),
            packageName = "com.example.reader",
            captureMode = ScreenCaptureMode.AUTO,
        )
        assertEquals(AnalysisTrack.JSX_ONLY, textPage.suggestedTrack)

        // 2. Sparse text page -> MULTIMODAL.
        val sparsePage = ScreenRepresentationEngine.buildRepresentation(
            root = box(
                packageName = "com.example.game",
                bounds = ScreenBounds(0, 0, 1080, 2340),
                children = listOf(
                    ScreenNode(
                        packageName = "com.example.game",
                        className = "android.widget.TextView",
                        text = "开始",
                        bounds = ScreenBounds(400, 1800, 680, 1900),
                    ),
                ),
            ),
            packageName = "com.example.game",
            captureMode = ScreenCaptureMode.AUTO,
        )
        assertEquals(AnalysisTrack.MULTIMODAL, sparsePage.suggestedTrack)

        // 3. Large WebView/Image surface -> MULTIMODAL.
        val webViewPage = ScreenRepresentationEngine.buildRepresentation(
            root = box(
                packageName = "com.example.browser",
                bounds = ScreenBounds(0, 0, 1080, 2340),
                children = listOf(
                    ScreenNode(
                        packageName = "com.example.browser",
                        className = "android.webkit.WebView",
                        bounds = ScreenBounds(0, 200, 1080, 2100),
                    ),
                    ScreenNode(
                        packageName = "com.example.browser",
                        className = "android.widget.TextView",
                        text = "商品详情页",
                        bounds = ScreenBounds(24, 60, 400, 140),
                    ),
                ),
            ),
            packageName = "com.example.browser",
            captureMode = ScreenCaptureMode.AUTO,
        )
        assertEquals(AnalysisTrack.MULTIMODAL, webViewPage.suggestedTrack)
        assertTrue(webViewPage.stats.hasLargeVisualSurface)

        // 4. Explicit VISUAL mode forces MULTIMODAL even on structured text page.
        val forcedVisual = ScreenRepresentationEngine.buildRepresentation(
            root = box(packageName = "com.example.reader", bounds = ScreenBounds(0, 0, 1080, 2340), children = textRows),
            packageName = "com.example.reader",
            captureMode = ScreenCaptureMode.VISUAL,
        )
        assertEquals(AnalysisTrack.MULTIMODAL, forcedVisual.suggestedTrack)
        assertEquals("user_visual_mode", forcedVisual.routingReason)
    }

    @Test
    fun mapsFlagSecureScreenshotErrorAndScalesScreenshotLongEdgeWithinBudget() {
        val blocked = ScreenRepresentationEngine.mapScreenshotErrorCode(3)
        assertTrue(blocked is ScreenshotOutcome.SecureWindowBlocked)
        assertEquals(
            "当前页面受隐私保护，已跳过画面采集",
            (blocked as ScreenshotOutcome.SecureWindowBlocked).userMessage,
        )

        val (w, h) = ScreenRepresentationEngine.computeScreenshotSize(1080, 2340, 1200)
        assertEquals(1200, maxOf(w, h))
        assertTrue(minOf(w, h) in 500..600)
    }
}
