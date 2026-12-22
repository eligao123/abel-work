package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.terminal.ArtifactPreviewKind
import org.mobileagent.v2.app.terminal.DeliveryFileEntry
import org.mobileagent.v2.app.terminal.RemoteArtifactPreviewPolicy
import org.mobileagent.v2.app.terminal.RemoteAuditedCommandPlanner
import org.mobileagent.v2.app.terminal.RemoteWorkstationQuickOps
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.WindowSecurityState

class ElderSafetyAndRemoteQuickOpsTest {

    @Test
    fun elderPageSafetyAdvisorDetectsFraudAndBillingTrapsWithoutDeclaringSafe() {
        val screenShare = ElderPageSafetyAdvisor.assessLabels(listOf("客服来电", "请打开屏幕共享并报出短信验证码"))
        assertEquals(ElderSafetyLevel.HIGH_RISK_STOP, screenShare.level)
        assertTrue("SCREEN_SHARING_OTP" in screenShare.detectedTags)
        assertTrue(screenShare.suggestCallFamily)

        val million = ElderPageSafetyAdvisor.assessLabels(listOf("您的微信百万保障即将到期", "立即取消以免扣费"))
        assertEquals(ElderSafetyLevel.HIGH_RISK_STOP, million.level)
        assertTrue("COVERAGE_FEE_SCAM" in million.detectedTags)

        val renewal = ElderPageSafetyAdvisor.assessLabels(listOf("0元领取月卡会员", "次月起每月自动续费 29 元"))
        assertEquals(ElderSafetyLevel.HIGH_RISK_STOP, renewal.level)
        assertTrue("AUTO_RENEWAL" in renewal.detectedTags)

        val addOn = ElderPageSafetyAdvisor.assessLabels(listOf("订单确认", "默认勾选退货运费险"))
        assertEquals(ElderSafetyLevel.CAUTION_VERIFY, addOn.level)
        assertTrue("ADD_ON" in addOn.detectedTags || "PRESELECTED" in addOn.detectedTags)

        val clean = ElderPageSafetyAdvisor.assessLabels(listOf("蔬菜配送", "番茄 500g ¥4.5"))
        assertEquals(ElderSafetyLevel.NO_OBVIOUS_TRAP, clean.level)
        assertFalse(clean.headlineZh.contains("绝对安全"))

        val protectedVerdict = ElderPageSafetyAdvisor.assessSurface(
            ObservedSurface(
                captureId = "cap-1",
                monotonicNanos = 1L,
                mode = ExecutionMode.MODE_1_ACCESSIBILITY,
                packageName = "com.bank.app",
                viewportWidthPx = 1080,
                viewportHeightPx = 2340,
                isSecureFlagSuspected = true,
                surfaceFingerprint = "fp-bank",
                windowSecurityState = WindowSecurityState.SUSPECTED_PROTECTED,
            ),
        )
        assertEquals(ElderSafetyLevel.CAUTION_VERIFY, protectedVerdict.level)
        assertTrue("PROTECTED_SURFACE" in protectedVerdict.detectedTags)
    }

    @Test
    fun remoteQuickOpsRespectElderLockAndValidateWorkspacePaths() {
        assertTrue(RemoteWorkstationQuickOps.availableTemplates(nodeReady = false, elderCare = false).isEmpty())
        assertTrue(RemoteWorkstationQuickOps.availableTemplates(nodeReady = true, elderCare = true).isEmpty())
        val templates = RemoteWorkstationQuickOps.availableTemplates(nodeReady = true, elderCare = false)
        assertEquals(4, templates.size)
        assertTrue(templates.all { it.requiresConfirmation })

        val ready = RemoteWorkstationQuickOps.buildValidatedPlan(
            RemoteWorkstationQuickOps.QuickOpId.GIT_STATUS,
            workspace = "mobile-agent-v2",
        ) as RemoteAuditedCommandPlanner.Result.Ready
        assertEquals("mobile-agent-v2", ready.plan.workspace)
        assertTrue(ready.plan.command.contains("status"))

        val traversal = RemoteWorkstationQuickOps.buildValidatedPlan(
            RemoteWorkstationQuickOps.QuickOpId.LIST_WORKSPACE,
            workspace = "../../etc",
        )
        assertTrue(traversal is RemoteAuditedCommandPlanner.Result.Rejected)
    }

    @Test
    fun remoteArtifactPreviewInfersKindsRedactsSecretsAndBlocksUnsafeSvg() {
        val md = RemoteArtifactPreviewPolicy.format(
            relativePath = "docs/report.md",
            sizeBytes = 2048L,
            sha256 = "b03ecaeec7b81d8831781140",
            rawContent = "# 诊断\nBearer sk-topsecret1234567890",
        )
        assertEquals(ArtifactPreviewKind.MARKDOWN, md.kind)
        assertEquals("2.0 KB", md.sizeLabel)
        assertEquals("b03ecaeec7b8", md.shortSha256)
        assertTrue(md.redacted)
        assertNotNull(md.previewText)
        assertFalse(md.previewText!!.contains("sk-topsecret"))

        val safeSvg = RemoteArtifactPreviewPolicy.format(
            relativePath = "charts/flow.svg",
            sizeBytes = 512L,
            sha256 = "abc123",
            rawContent = """<svg xmlns="http://www.w3.org/2000/svg"><circle cx="10" cy="10" r="5"/></svg>""",
        )
        assertEquals(ArtifactPreviewKind.SVG_GRAPHIC, safeSvg.kind)
        assertNull(safeSvg.blockedReason)

        val unsafeSvg = RemoteArtifactPreviewPolicy.format(
            relativePath = "charts/evil.svg",
            rawContent = """<svg xmlns="http://www.w3.org/2000/svg"><script>alert(1)</script></svg>""",
        )
        assertEquals(ArtifactPreviewKind.METADATA_ONLY, unsafeSvg.kind)
        assertNull(unsafeSvg.previewText)
        assertNotNull(unsafeSvg.blockedReason)

        val diffEntry = RemoteArtifactPreviewPolicy.formatDeliveryEntry(
            entry = DeliveryFileEntry("patches/fix.diff", false, 10, 2),
            rawContent = "a".repeat(RemoteArtifactPreviewPolicy.MAX_PREVIEW_CHARS + 50),
        )
        assertEquals(ArtifactPreviewKind.DIFF, diffEntry.kind)
        assertTrue(diffEntry.truncated)
        assertEquals(RemoteArtifactPreviewPolicy.MAX_PREVIEW_CHARS, diffEntry.previewText!!.length)
    }
}
