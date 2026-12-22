package org.mobileagent.v2.app.ops

import org.mobileagent.v2.app.EncryptedConfigStore

/** Pure OTA presentation helpers shared by workstation and standard builds. */
internal object OtaUiPolicy {
    fun buildLabel(flavor: String, channel: String, versionName: String, versionCode: Int): String =
        "$flavor / $channel · $versionName · version_code $versionCode"

    fun checkFailureMessage(
        source: EncryptedConfigStore.OtaUpdateSource,
        kind: MarsOpsOtaClient.ErrorKind,
        status: Int?,
        githubTokenConfigured: Boolean,
    ): String {
        val statusLabel = status?.let { "\nHTTP $it" }.orEmpty()
        if (source != EncryptedConfigStore.OtaUpdateSource.GITHUB) return kind.message + statusLabel
        return when {
            kind == MarsOpsOtaClient.ErrorKind.UNAUTHORIZED && status == 401 && !githubTokenConfigured ->
                "GitHub 返回 HTTP 401：当前仓库需要 PAT，但尚未配置。请在「应用更新源」配置具有 Contents: Read 权限的只读 Token；公开仓库可留空。"
            kind == MarsOpsOtaClient.ErrorKind.UNAUTHORIZED && status == 403 && !githubTokenConfigured ->
                "GitHub 返回 HTTP 403：当前请求没有可用的 PAT，或仓库拒绝匿名访问。请在「应用更新源」配置具有 Contents: Read 权限的只读 Token。"
            kind == MarsOpsOtaClient.ErrorKind.UNAUTHORIZED && status == 403 ->
                "GitHub 返回 HTTP 403：Token 无权访问仓库或请求受到限制。请确认 Token 未过期，并授予 Contents: Read 权限。"
            kind == MarsOpsOtaClient.ErrorKind.UNAUTHORIZED ->
                "GitHub 鉴权失败：请检查只读 PAT 是否有效，并确认它能访问当前仓库。$statusLabel"
            kind == MarsOpsOtaClient.ErrorKind.RELEASE_SUPERSEDED && status == 404 ->
                "GitHub 返回 HTTP 404：Release/资源不存在，或私有仓库对当前 Token 不可见。请确认仓库、通道标签和 PAT 权限。"
            else -> kind.message + statusLabel
        }
    }

    fun noReleaseMessage(
        flavor: String,
        channel: String,
        source: EncryptedConfigStore.OtaUpdateSource,
        repo: String,
        tag: String,
    ): String = if (source == EncryptedConfigStore.OtaUpdateSource.GITHUB) {
        "$repo 尚未找到通道标签 $tag（GitHub 常见为 HTTP 404）。请确认仓库和通道；私有仓库请配置可读 PAT。"
    } else {
        "$flavor / $channel 暂无已发布的 OTA 版本。"
    }

    fun installLaunchedMessage(flavor: String, channel: String): String =
        "请按系统提示确认安装（通道：$flavor / $channel）。若提示签名不一致或无法覆盖，请确认没有切换 debug/release 或 workstation/standard 包；必要时备份数据后卸载旧包再安装同一渠道版本。"

    fun installPermissionMessage(): String =
        "请在系统设置中为 Abel 开启「允许安装未知应用」，授权后返回此页继续安装。"

    fun fileProviderAuthority(packageName: String): String = "$packageName.fileprovider"
}
