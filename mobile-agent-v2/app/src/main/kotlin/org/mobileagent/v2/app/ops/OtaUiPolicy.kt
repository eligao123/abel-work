package org.mobileagent.v2.app.ops

import org.mobileagent.v2.app.EncryptedConfigStore

/** Pure OTA presentation helpers shared by workstation and standard builds. */
internal object OtaUiPolicy {
    fun buildLabel(flavor: String, channel: String, versionName: String, versionCode: Int): String =
        "$flavor / $channel · $versionName · version_code $versionCode"

    fun homeSummary(
        flavor: String,
        channel: String,
        versionName: String,
        versionCode: Int,
        developerMode: Boolean,
        inProgress: Boolean = false,
    ): String = when {
        inProgress -> "正在检查更新…"
        developerMode -> "当前通道 ${buildLabel(flavor, channel, versionName, versionCode)} · 点击检查更新"
        channel == "debug" -> "当前版本 v$versionName（调试版）· 点击检查更新"
        else -> "当前版本 v$versionName · 点击检查更新"
    }

    fun checkFailureMessage(
        source: EncryptedConfigStore.OtaUpdateSource,
        kind: MarsOpsOtaClient.ErrorKind,
        status: Int?,
        githubTokenConfigured: Boolean,
        developerMode: Boolean = true,
    ): String {
        val statusLabel = status?.let { "\nHTTP $it" }.orEmpty()
        if (source != EncryptedConfigStore.OtaUpdateSource.GITHUB) return kind.message + statusLabel
        if (status == 429) {
            return "GitHub 访问过于频繁，请稍后重试，或点击下方用浏览器直接下载最新安装包。"
        }
        if (!developerMode) {
            return when (kind) {
                MarsOpsOtaClient.ErrorKind.NETWORK_ERROR,
                MarsOpsOtaClient.ErrorKind.TIMEOUT,
                -> "无法连接官方更新服务器，请检查网络或代理后重试，也可点击下方用浏览器直接下载最新安装包。"
                MarsOpsOtaClient.ErrorKind.UNAUTHORIZED ->
                    "无法访问当前更新仓库，请稍后重试，或点击下方用浏览器直接下载最新安装包。"
                else -> "检查更新暂时失败，请稍后重试，或点击下方用浏览器直接下载最新安装包。"
            }
        }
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
        developerMode: Boolean = true,
    ): String {
        if (source == EncryptedConfigStore.OtaUpdateSource.GITHUB) {
            if (!developerMode) {
                return if (channel == "debug") {
                    "当前安装的是开发测试版，无法直接接收正式版自动更新。请点击下方打开下载页安装正式版 APK。"
                } else {
                    "官方仓库暂未发布可更新的新版本，请稍后再试或点击下方查看发布页。"
                }
            }
            return "$repo 尚未找到通道标签 $tag（GitHub 常见为 HTTP 404）。请确认仓库和通道；私有仓库请配置可读 PAT。"
        }
        return "$flavor / $channel 暂无已发布的 OTA 版本。"
    }

    fun browserReleasesUrl(repoSlug: String): String = "https://github.com/$repoSlug/releases"

    fun installLaunchedMessage(flavor: String, channel: String): String =
        "请按系统提示确认安装（通道：$flavor / $channel）。若提示签名不一致或无法覆盖，请确认没有切换 debug/release 或 workstation/standard 包；必要时备份数据后卸载旧包再安装同一渠道版本。"

    fun installPermissionMessage(): String =
        "请在系统设置中为 Abel 开启「允许安装未知应用」，授权后返回此页继续安装。"

    fun fileProviderAuthority(packageName: String): String = "$packageName.fileprovider"
}
