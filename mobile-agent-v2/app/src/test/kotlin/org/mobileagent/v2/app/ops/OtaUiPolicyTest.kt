package org.mobileagent.v2.app.ops

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EncryptedConfigStore

class OtaUiPolicyTest {
    @Test
    fun buildAndInstallLabelsExposeChannelVersionAndActionableConflictHint() {
        assertEquals(
            "workstation / debug · 2.0-test · version_code 42",
            OtaUiPolicy.buildLabel("workstation", "debug", "2.0-test", 42),
        )
        val installMessage = OtaUiPolicy.installLaunchedMessage("standard", "debug")
        assertTrue(installMessage.contains("standard / debug"))
        assertTrue(installMessage.contains("签名不一致"))
        assertTrue(installMessage.contains("debug/release"))
    }

    @Test
    fun githubFailureMessagesExplainPatPermissionAndNotFoundCases() {
        val source = EncryptedConfigStore.OtaUpdateSource.GITHUB
        assertTrue(OtaUiPolicy.checkFailureMessage(source, MarsOpsOtaClient.ErrorKind.UNAUTHORIZED, 401, false)
            .contains("PAT"))
        assertTrue(OtaUiPolicy.checkFailureMessage(source, MarsOpsOtaClient.ErrorKind.UNAUTHORIZED, 403, false)
            .contains("PAT"))
        assertTrue(OtaUiPolicy.checkFailureMessage(source, MarsOpsOtaClient.ErrorKind.UNAUTHORIZED, 403, true)
            .contains("Contents: Read"))
        assertTrue(OtaUiPolicy.checkFailureMessage(source, MarsOpsOtaClient.ErrorKind.RELEASE_SUPERSEDED, 404, true)
            .contains("HTTP 404"))
        assertTrue(OtaUiPolicy.noReleaseMessage("standard", "debug", source, "owner/repo", "ota-standard-debug")
            .contains("HTTP 404"))
    }

    @Test
    fun fileProviderAuthorityFollowsBothApplicationIds() {
        assertEquals("com.termux.fileprovider", OtaUiPolicy.fileProviderAuthority("com.termux"))
        assertEquals(
            "org.mobileagent.v2.app.fileprovider",
            OtaUiPolicy.fileProviderAuthority("org.mobileagent.v2.app"),
        )
    }

    @Test
    fun unknownSourcesMessageIsDirectlyActionable() {
        assertTrue(OtaUiPolicy.installPermissionMessage().contains("允许安装未知应用"))
    }

    @Test
    fun normalUserCopyHidesPatJargonAndExplainsRateLimitAndDebugBuilds() {
        val source = EncryptedConfigStore.OtaUpdateSource.GITHUB
        assertEquals(
            "正在检查更新…",
            OtaUiPolicy.homeSummary("publicBeta", "release", "3.5.0", 3050099, developerMode = false, inProgress = true),
        )
        assertEquals(
            "当前版本 v3.5.0 · 点击检查更新",
            OtaUiPolicy.homeSummary("publicBeta", "release", "3.5.0", 3050099, developerMode = false),
        )
        assertEquals(
            "当前版本 v3.5.0（调试版）· 点击检查更新",
            OtaUiPolicy.homeSummary("standard", "debug", "3.5.0", 3050099, developerMode = false),
        )
        assertTrue(
            OtaUiPolicy.homeSummary("publicBeta", "release", "3.5.0", 3050099, developerMode = true)
                .contains("version_code 3050099"),
        )

        val userUnauthorized = OtaUiPolicy.checkFailureMessage(
            source, MarsOpsOtaClient.ErrorKind.UNAUTHORIZED, 403, false, developerMode = false,
        )
        assertTrue(!userUnauthorized.contains("PAT"))
        assertTrue(!userUnauthorized.contains("应用更新源"))
        assertTrue(userUnauthorized.contains("浏览器"))

        val rateLimited = OtaUiPolicy.checkFailureMessage(
            source, MarsOpsOtaClient.ErrorKind.HTTP_ERROR, 429, false, developerMode = false,
        )
        assertTrue(rateLimited.contains("过于频繁"))
        assertTrue(rateLimited.contains("浏览器"))

        assertTrue(
            OtaUiPolicy.noReleaseMessage("standard", "debug", source, "eligao123/abel-work", "ota-standard-debug", developerMode = false)
                .contains("开发测试版"),
        )
        assertTrue(
            OtaUiPolicy.noReleaseMessage("publicBeta", "release", source, "eligao123/abel-work", "ota-public-beta-release", developerMode = false)
                .contains("暂未发布"),
        )
        assertEquals("https://github.com/eligao123/abel-work/releases", OtaUiPolicy.browserReleasesUrl("eligao123/abel-work"))
    }
}
