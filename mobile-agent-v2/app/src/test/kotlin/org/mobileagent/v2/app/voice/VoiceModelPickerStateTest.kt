package org.mobileagent.v2.app.voice

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.model.DefaultLocalModelManifest
import org.mobileagent.v2.app.model.LocalModelCategory
import org.mobileagent.v2.app.model.LocalModelErrorCode
import org.mobileagent.v2.app.model.LocalModelInstallState
import org.mobileagent.v2.app.model.LocalModelPackageSnapshot
import org.mobileagent.v2.app.tool.approval.voice.VoiceprintTemplateState
import org.mobileagent.v2.app.tool.approval.voice.VoiceprintTemplateStatus
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import java.io.File

class VoiceModelPickerStateTest {
    @Test
    fun `picker shows dual dropdown labels, download CTA, progress, unlock and cross-model warning`() {
        val manifest = DefaultLocalModelManifest.MANIFEST
        val emptySnapshot = LocalModelPackageSnapshot(
            activeVoiceprintModelId = null,
            activeAsrModelId = null,
            states = emptyMap(),
            manifest = manifest,
        )

        val initialUi = VoiceModelPickerStateResolver.resolve(
            snapshot = emptySnapshot,
            selectedVoiceprintId = DefaultLocalModelManifest.MODEL_CAMPP_ZH_LITE,
            selectedAsrId = DefaultLocalModelManifest.MODEL_SENSEVOICE_SMALL_INT8,
            voiceprintTemplateStatus = null,
        )
        assertEquals(2, initialUi.voiceprint.options.size)
        assertEquals(3, initialUi.asr.options.size)
        assertTrue(initialUi.voiceprint.options[0].dropdownLabel.contains("未下载"))
        assertTrue(initialUi.voiceprint.primaryAction is ModelPrimaryAction.DownloadAndActivate)
        assertTrue((initialUi.voiceprint.primaryAction as ModelPrimaryAction.DownloadAndActivate).label.startsWith("下载并启用（约"))
        assertFalse(initialUi.enrollment.canEnroll)

        // Downloading state displays percent and progress.
        val downloadingSnapshot = emptySnapshot.copy(
            states = mapOf(
                DefaultLocalModelManifest.MODEL_CAMPP_ZH_LITE to LocalModelInstallState.Downloading(
                    downloadedBytes = 14L * 1024L * 1024L,
                    totalBytes = 28L * 1024L * 1024L,
                    percent = 50,
                    stageLabel = "下载中",
                ),
            ),
        )
        val dlUi = VoiceModelPickerStateResolver.resolve(
            snapshot = downloadingSnapshot,
            selectedVoiceprintId = DefaultLocalModelManifest.MODEL_CAMPP_ZH_LITE,
            selectedAsrId = DefaultLocalModelManifest.MODEL_SENSEVOICE_SMALL_INT8,
            voiceprintTemplateStatus = null,
        )
        assertTrue(dlUi.voiceprint.isDownloading)
        assertEquals(50, dlUi.voiceprint.progressPercent)
        assertTrue(dlUi.voiceprint.primaryAction is ModelPrimaryAction.Downloading)

        // Error state surfaces retry CTA with danger semantic.
        val errorSnapshot = emptySnapshot.copy(
            states = mapOf(
                DefaultLocalModelManifest.MODEL_CAMPP_ZH_LITE to LocalModelInstallState.Error(
                    code = LocalModelErrorCode.SHA256_MISMATCH,
                    message = "SHA-256 校验失败",
                ),
            ),
        )
        val errUi = VoiceModelPickerStateResolver.resolve(
            snapshot = errorSnapshot,
            selectedVoiceprintId = DefaultLocalModelManifest.MODEL_CAMPP_ZH_LITE,
            selectedAsrId = DefaultLocalModelManifest.MODEL_SENSEVOICE_SMALL_INT8,
            voiceprintTemplateStatus = null,
        )
        assertEquals(MarsSemantic.DANGER, errUi.voiceprint.statusSemantic)
        assertTrue(errUi.voiceprint.primaryAction is ModelPrimaryAction.RetryDownload)

        // Installed & active voiceprint immediately unlocks enrollment.
        val installedVpSnapshot = LocalModelPackageSnapshot(
            activeVoiceprintModelId = DefaultLocalModelManifest.MODEL_CAMPP_ZH_LITE,
            activeAsrModelId = DefaultLocalModelManifest.MODEL_SENSEVOICE_SMALL_INT8,
            states = mapOf(
                DefaultLocalModelManifest.MODEL_CAMPP_ZH_LITE to LocalModelInstallState.Installed(
                    modelId = DefaultLocalModelManifest.MODEL_CAMPP_ZH_LITE,
                    category = LocalModelCategory.VOICEPRINT,
                    directory = File("/tmp/vp"),
                    installedBytes = 28_281_139L,
                    primaryEntrySha256 = "a".repeat(64),
                ),
                DefaultLocalModelManifest.MODEL_SENSEVOICE_SMALL_INT8 to LocalModelInstallState.Installed(
                    modelId = DefaultLocalModelManifest.MODEL_SENSEVOICE_SMALL_INT8,
                    category = LocalModelCategory.ASR,
                    directory = File("/tmp/asr"),
                    installedBytes = 241_877_259L,
                    primaryEntrySha256 = "b".repeat(64),
                ),
            ),
            manifest = manifest,
        )
        val unlockedUi = VoiceModelPickerStateResolver.resolve(
            snapshot = installedVpSnapshot,
            selectedVoiceprintId = DefaultLocalModelManifest.MODEL_CAMPP_ZH_LITE,
            selectedAsrId = DefaultLocalModelManifest.MODEL_SENSEVOICE_SMALL_INT8,
            voiceprintTemplateStatus = VoiceprintTemplateStatus(
                modelId = DefaultLocalModelManifest.MODEL_CAMPP_ZH_LITE,
                state = VoiceprintTemplateState.NEEDS_ENROLLMENT,
                enrolledModelIds = emptySet(),
            ),
            justUnlockedModelId = DefaultLocalModelManifest.MODEL_CAMPP_ZH_LITE,
        )
        assertTrue(unlockedUi.enrollment.canEnroll)
        assertTrue(unlockedUi.voiceprint.options[0].dropdownLabel.contains("使用中"))
        assertTrue(unlockedUi.asr.options[0].dropdownLabel.contains("使用中"))
        assertTrue(unlockedUi.enrollment.statusBanner.contains("校验通过"))

        // Switching to a second installed voiceprint model without template triggers warning & blocks gate.
        val switchedSnapshot = installedVpSnapshot.copy(
            activeVoiceprintModelId = DefaultLocalModelManifest.MODEL_CAMPP_MULTI_STD,
            states = installedVpSnapshot.states + (
                DefaultLocalModelManifest.MODEL_CAMPP_MULTI_STD to LocalModelInstallState.Installed(
                    modelId = DefaultLocalModelManifest.MODEL_CAMPP_MULTI_STD,
                    category = LocalModelCategory.VOICEPRINT,
                    directory = File("/tmp/vp2"),
                    installedBytes = 29_600_000L,
                    primaryEntrySha256 = "c".repeat(64),
                )
            ),
        )
        val switchedUi = VoiceModelPickerStateResolver.resolve(
            snapshot = switchedSnapshot,
            selectedVoiceprintId = DefaultLocalModelManifest.MODEL_CAMPP_MULTI_STD,
            selectedAsrId = DefaultLocalModelManifest.MODEL_SENSEVOICE_SMALL_INT8,
            voiceprintTemplateStatus = VoiceprintTemplateStatus(
                modelId = DefaultLocalModelManifest.MODEL_CAMPP_MULTI_STD,
                state = VoiceprintTemplateState.NEEDS_REENROLL_SWITCHED,
                enrolledModelIds = setOf(DefaultLocalModelManifest.MODEL_CAMPP_ZH_LITE),
            ),
        )
        assertTrue(switchedUi.enrollment.canEnroll)
        assertFalse(switchedUi.enrollment.canEnableApprovalGate)
        assertTrue(switchedUi.enrollment.needsReenrollmentForSwitchedModel)
        assertEquals(MarsSemantic.WARNING, switchedUi.enrollment.bannerSemantic)
        assertTrue(switchedUi.voiceprint.options[0].dropdownLabel.contains("已就绪"))
        assertTrue(switchedUi.voiceprint.options[1].dropdownLabel.contains("使用中"))
    }
}
