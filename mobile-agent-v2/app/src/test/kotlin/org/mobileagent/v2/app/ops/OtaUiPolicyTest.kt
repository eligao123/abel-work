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
}
