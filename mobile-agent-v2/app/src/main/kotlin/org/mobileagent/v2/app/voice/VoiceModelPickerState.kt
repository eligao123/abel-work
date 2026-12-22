package org.mobileagent.v2.app.voice

import org.mobileagent.v2.app.model.LocalModelCategory
import org.mobileagent.v2.app.model.LocalModelInstallState
import org.mobileagent.v2.app.model.LocalModelPackageItem
import org.mobileagent.v2.app.model.LocalModelPackageSnapshot
import org.mobileagent.v2.app.tool.approval.voice.VoiceprintTemplateState
import org.mobileagent.v2.app.tool.approval.voice.VoiceprintTemplateStatus
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import java.util.Locale

enum class ModelOptionStatus(val labelZh: String) {
    NOT_DOWNLOADED("未下载"),
    DOWNLOADING("下载中"),
    VERIFYING("校验中"),
    READY("已就绪"),
    ACTIVE("使用中"),
    ERROR("失败"),
}

data class VoiceModelDropdownOption(
    val modelId: String,
    val category: LocalModelCategory,
    val displayName: String,
    val quantization: String,
    val approxSizeLabel: String,
    val status: ModelOptionStatus,
    val dropdownLabel: String,
)

sealed interface ModelPrimaryAction {
    data class DownloadAndActivate(val modelId: String, val label: String) : ModelPrimaryAction
    data class RetryDownload(val modelId: String, val label: String, val errorMessage: String) : ModelPrimaryAction
    data class Downloading(val modelId: String, val percent: Int, val statusLine: String) : ModelPrimaryAction
    data class Verifying(val modelId: String, val statusLine: String) : ModelPrimaryAction
    data class ActivateInstalled(val modelId: String, val label: String) : ModelPrimaryAction
    data class ActiveReady(val modelId: String, val label: String, val statusLine: String) : ModelPrimaryAction
}

data class VoiceModelPickerBlockState(
    val category: LocalModelCategory,
    val options: List<VoiceModelDropdownOption>,
    val selectedModelId: String?,
    val selectedIndex: Int,
    val primaryAction: ModelPrimaryAction,
    val statusLine: String,
    val statusSemantic: MarsSemantic,
    val progressPercent: Int?,
    val canUninstall: Boolean,
    val isDownloading: Boolean,
)

data class VoiceprintEnrollmentUiState(
    val canEnroll: Boolean,
    val canEnableApprovalGate: Boolean,
    val statusBanner: String,
    val bannerSemantic: MarsSemantic,
    val enrollButtonLabel: String,
    val needsReenrollmentForSwitchedModel: Boolean,
)

data class VoiceModelPickerUiModel(
    val voiceprint: VoiceModelPickerBlockState,
    val asr: VoiceModelPickerBlockState,
    val enrollment: VoiceprintEnrollmentUiState,
)

object VoiceModelPickerStateResolver {
    fun resolve(
        snapshot: LocalModelPackageSnapshot,
        selectedVoiceprintId: String?,
        selectedAsrId: String?,
        voiceprintTemplateStatus: VoiceprintTemplateStatus?,
        justUnlockedModelId: String? = null,
    ): VoiceModelPickerUiModel {
        val voiceprintBlock = resolveBlock(
            category = LocalModelCategory.VOICEPRINT,
            items = snapshot.manifest.modelsFor(LocalModelCategory.VOICEPRINT),
            activeId = snapshot.activeVoiceprintModelId,
            selectedId = selectedVoiceprintId,
            states = snapshot.states,
        )
        val asrBlock = resolveBlock(
            category = LocalModelCategory.ASR,
            items = snapshot.manifest.modelsFor(LocalModelCategory.ASR),
            activeId = snapshot.activeAsrModelId,
            selectedId = selectedAsrId,
            states = snapshot.states,
        )
        val enrollment = resolveEnrollment(
            snapshot = snapshot,
            selectedVoiceprintId = voiceprintBlock.selectedModelId,
            templateStatus = voiceprintTemplateStatus,
            justUnlockedModelId = justUnlockedModelId,
        )
        return VoiceModelPickerUiModel(
            voiceprint = voiceprintBlock,
            asr = asrBlock,
            enrollment = enrollment,
        )
    }

    private fun resolveBlock(
        category: LocalModelCategory,
        items: List<LocalModelPackageItem>,
        activeId: String?,
        selectedId: String?,
        states: Map<String, LocalModelInstallState>,
    ): VoiceModelPickerBlockState {
        if (items.isEmpty()) {
            return VoiceModelPickerBlockState(
                category = category,
                options = emptyList(),
                selectedModelId = null,
                selectedIndex = -1,
                primaryAction = ModelPrimaryAction.DownloadAndActivate("", "暂无可用模型"),
                statusLine = "暂无可用的${category.labelZh}清单",
                statusSemantic = MarsSemantic.NEUTRAL,
                progressPercent = null,
                canUninstall = false,
                isDownloading = false,
            )
        }

        val options = items.map { item ->
            val state = states[item.modelId] ?: LocalModelInstallState.NotInstalled
            val isActive = activeId == item.modelId && state is LocalModelInstallState.Installed
            val status = when (state) {
                is LocalModelInstallState.NotInstalled -> ModelOptionStatus.NOT_DOWNLOADED
                is LocalModelInstallState.Downloading -> ModelOptionStatus.DOWNLOADING
                is LocalModelInstallState.Verifying -> ModelOptionStatus.VERIFYING
                is LocalModelInstallState.Installed -> if (isActive) ModelOptionStatus.ACTIVE else ModelOptionStatus.READY
                is LocalModelInstallState.Error -> ModelOptionStatus.ERROR
            }
            val sizeMb = item.approxSizeMb().coerceAtLeast(1)
            val approxSizeLabel = "约 $sizeMb MB"
            val specPart = item.quantization.ifBlank { "ONNX" }
            val label = "${item.displayName} · $approxSizeLabel · $specPart · [${status.labelZh}]"
            VoiceModelDropdownOption(
                modelId = item.modelId,
                category = category,
                displayName = item.displayName,
                quantization = specPart,
                approxSizeLabel = approxSizeLabel,
                status = status,
                dropdownLabel = label,
            )
        }

        val resolvedSelectedId = selectedId?.takeIf { id -> items.any { it.modelId == id } }
            ?: activeId?.takeIf { id -> items.any { it.modelId == id } }
            ?: items.first().modelId
        val selectedIndex = items.indexOfFirst { it.modelId == resolvedSelectedId }.coerceAtLeast(0)
        val selectedItem = items[selectedIndex]
        val selectedState = states[selectedItem.modelId] ?: LocalModelInstallState.NotInstalled
        val approxMb = selectedItem.approxSizeMb().coerceAtLeast(1)
        val isActive = activeId == selectedItem.modelId && selectedState is LocalModelInstallState.Installed

        val primaryAction: ModelPrimaryAction
        val statusLine: String
        val statusSemantic: MarsSemantic
        val progressPercent: Int?
        val canUninstall: Boolean
        val isDownloading: Boolean

        when (selectedState) {
            LocalModelInstallState.NotInstalled -> {
                primaryAction = ModelPrimaryAction.DownloadAndActivate(
                    modelId = selectedItem.modelId,
                    label = "下载并启用（约 $approxMb MB）",
                )
                statusLine = "未下载 · 约 $approxMb MB · ${selectedItem.quantization}"
                statusSemantic = MarsSemantic.NEUTRAL
                progressPercent = null
                canUninstall = false
                isDownloading = false
            }
            is LocalModelInstallState.Downloading -> {
                val dl = formatBytesMb(selectedState.downloadedBytes)
                val tot = formatBytesMb(selectedState.totalBytes.takeIf { it > 0L } ?: selectedItem.sizeBytes)
                val line = "${selectedState.stageLabel} ${selectedState.percent}% · $dl / $tot MB"
                primaryAction = ModelPrimaryAction.Downloading(selectedItem.modelId, selectedState.percent, line)
                statusLine = line
                statusSemantic = MarsSemantic.ACCENT
                progressPercent = selectedState.percent
                canUninstall = false
                isDownloading = true
            }
            LocalModelInstallState.Verifying -> {
                val line = "正在校验 SHA-256 与模型入口文件…"
                primaryAction = ModelPrimaryAction.Verifying(selectedItem.modelId, line)
                statusLine = line
                statusSemantic = MarsSemantic.ACCENT
                progressPercent = null
                canUninstall = false
                isDownloading = true
            }
            is LocalModelInstallState.Installed -> {
                val actualMb = formatBytesMb(selectedState.installedBytes)
                if (isActive) {
                    val line = "使用中 · 已校验就绪（$actualMb MB）"
                    primaryAction = ModelPrimaryAction.ActiveReady(selectedItem.modelId, "已启用", line)
                    statusLine = line
                    statusSemantic = MarsSemantic.SUCCESS
                } else {
                    val line = "已就绪（$actualMb MB）· 点击启用"
                    primaryAction = ModelPrimaryAction.ActivateInstalled(selectedItem.modelId, "设为当前使用")
                    statusLine = line
                    statusSemantic = MarsSemantic.NEUTRAL
                }
                progressPercent = null
                canUninstall = true
                isDownloading = false
            }
            is LocalModelInstallState.Error -> {
                primaryAction = ModelPrimaryAction.RetryDownload(
                    modelId = selectedItem.modelId,
                    label = "重试下载（约 $approxMb MB）",
                    errorMessage = selectedState.message,
                )
                statusLine = "下载或校验失败：${selectedState.message}"
                statusSemantic = MarsSemantic.DANGER
                progressPercent = null
                canUninstall = false
                isDownloading = false
            }
        }

        return VoiceModelPickerBlockState(
            category = category,
            options = options,
            selectedModelId = selectedItem.modelId,
            selectedIndex = selectedIndex,
            primaryAction = primaryAction,
            statusLine = statusLine,
            statusSemantic = statusSemantic,
            progressPercent = progressPercent,
            canUninstall = canUninstall,
            isDownloading = isDownloading,
        )
    }

    private fun resolveEnrollment(
        snapshot: LocalModelPackageSnapshot,
        selectedVoiceprintId: String?,
        templateStatus: VoiceprintTemplateStatus?,
        justUnlockedModelId: String?,
    ): VoiceprintEnrollmentUiState {
        val activeVoiceprintId = snapshot.activeVoiceprintModelId
        val activeVoiceprintInstalled = activeVoiceprintId != null && snapshot.isInstalled(activeVoiceprintId)
        val activeAsrInstalled = snapshot.activeAsrModelId != null && snapshot.isInstalled(snapshot.activeAsrModelId)
        val targetModelId = selectedVoiceprintId ?: activeVoiceprintId

        if (!activeVoiceprintInstalled) {
            return VoiceprintEnrollmentUiState(
                canEnroll = false,
                canEnableApprovalGate = false,
                statusBanner = "请先在上方选择并下载本机声纹模型（CAM++），校验通过后即可直接录制声纹。",
                bannerSemantic = MarsSemantic.NEUTRAL,
                enrollButtonLabel = "注册 / 重录声纹（需先下载声纹模型）",
                needsReenrollmentForSwitchedModel = false,
            )
        }

        val resolvedStatus = templateStatus?.takeIf { it.modelId == activeVoiceprintId }
            ?: VoiceprintTemplateStatus(
                modelId = activeVoiceprintId!!,
                state = VoiceprintTemplateState.NEEDS_ENROLLMENT,
                enrolledModelIds = emptySet(),
            )

        val itemName = snapshot.manifest.find(LocalModelCategory.VOICEPRINT, activeVoiceprintId)?.displayName
            ?: activeVoiceprintId.orEmpty()

        return when (resolvedStatus.state) {
            VoiceprintTemplateState.ENROLLED_READY -> {
                val revText = resolvedStatus.templateRevision?.let { " · 模板版本 v$it" }.orEmpty()
                val asrHint = if (activeAsrInstalled) {
                    "声纹审批门禁条件已齐备。"
                } else {
                    "如需开启审批门禁，请同步下载上方本机语音识别模型（ASR）。"
                }
                VoiceprintEnrollmentUiState(
                    canEnroll = true,
                    canEnableApprovalGate = activeAsrInstalled,
                    statusBanner = "当前模型「$itemName」已录制声纹$revText。$asrHint",
                    bannerSemantic = if (activeAsrInstalled) MarsSemantic.SUCCESS else MarsSemantic.NEUTRAL,
                    enrollButtonLabel = "重新录制声纹",
                    needsReenrollmentForSwitchedModel = false,
                )
            }
            VoiceprintTemplateState.NEEDS_REENROLL_SWITCHED -> {
                VoiceprintEnrollmentUiState(
                    canEnroll = true,
                    canEnableApprovalGate = false,
                    statusBanner = "已切换声纹模型「$itemName」，该模型尚未录制声纹模板。请重新录制声纹，防止审批门禁跨模型误判。",
                    bannerSemantic = MarsSemantic.WARNING,
                    enrollButtonLabel = "为新模型录制声纹",
                    needsReenrollmentForSwitchedModel = true,
                )
            }
            VoiceprintTemplateState.NEEDS_ENROLLMENT -> {
                val unlockedPrefix = if (justUnlockedModelId != null && justUnlockedModelId == targetModelId) {
                    "声纹模型「$itemName」校验通过并已启用，现可立即录制本机声纹。"
                } else {
                    "声纹模型「$itemName」已就绪，请点击下方「注册 / 重录声纹」完成 4 句录制。"
                }
                VoiceprintEnrollmentUiState(
                    canEnroll = true,
                    canEnableApprovalGate = false,
                    statusBanner = unlockedPrefix,
                    bannerSemantic = MarsSemantic.ACCENT,
                    enrollButtonLabel = "立即注册声纹",
                    needsReenrollmentForSwitchedModel = false,
                )
            }
        }
    }

    fun formatBytesMb(bytes: Long): String {
        if (bytes <= 0L) return "0.0"
        val mb = bytes.toDouble() / (1024.0 * 1024.0)
        return String.format(Locale.US, "%.1f", mb)
    }
}
