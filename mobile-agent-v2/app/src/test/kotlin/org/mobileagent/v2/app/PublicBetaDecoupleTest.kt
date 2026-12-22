package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.ops.GithubOtaClient
import org.mobileagent.v2.app.screen.ScreenRepresentationEngine

class PublicBetaDecoupleTest {

    @Test
    fun publicBetaDefaultsUseLoopbackAndRejectPrivateHttp() {
        assertEquals("http://127.0.0.1:9100", EncryptedConfigStore.DEFAULT_MARS_OPS_BASE_URL)
        if (BuildConfig.PUBLIC_BETA) {
            assertEquals("eligao123/abel-work", EncryptedConfigStore.DEFAULT_GITHUB_OTA_REPO)
            assertEquals("eligao123/abel-work", BuildConfig.DEFAULT_GITHUB_OTA_REPO)
        } else {
            assertEquals(BuildConfig.DEFAULT_GITHUB_OTA_REPO, EncryptedConfigStore.DEFAULT_GITHUB_OTA_REPO)
            assertTrue(EncryptedConfigStore.DEFAULT_GITHUB_OTA_REPO.isNotBlank())
        }
        assertEquals(
            "http://127.0.0.1:9100",
            EncryptedConfigStore.normalizeMarsOpsBaseUrl("http://127.0.0.1:9100/"),
        )
        assertThrows(IllegalArgumentException::class.java) {
            EncryptedConfigStore.normalizeMarsOpsBaseUrl("http://192.168.1.10:9100")
        }
    }

    @Test
    fun buildConfigMatchesVariantAndOtaFlavorTag() {
        when (BuildConfig.FLAVOR) {
            "publicBeta" -> {
                assertEquals("work.abel.beta", BuildConfig.APPLICATION_ID)
                assertTrue(BuildConfig.PUBLIC_BETA)
                assertEquals("public-beta", BuildConfig.OTA_FLAVOR_TAG)
                assertEquals(
                    "ota-public-beta-release",
                    GithubOtaClient.releaseTagFor(BuildConfig.OTA_FLAVOR_TAG, "release"),
                )
            }
            "standard" -> {
                assertEquals("org.mobileagent.v2.app", BuildConfig.APPLICATION_ID)
                assertFalse(BuildConfig.PUBLIC_BETA)
                assertEquals("standard", BuildConfig.OTA_FLAVOR_TAG)
                assertEquals(
                    "ota-standard-release",
                    GithubOtaClient.releaseTagFor(BuildConfig.OTA_FLAVOR_TAG, "release"),
                )
            }
            "workstation" -> {
                assertEquals("com.termux", BuildConfig.APPLICATION_ID)
                assertFalse(BuildConfig.PUBLIC_BETA)
                assertEquals("workstation", BuildConfig.OTA_FLAVOR_TAG)
            }
            else -> fail("unexpected flavor: ${BuildConfig.FLAVOR}")
        }
    }

    @Test
    fun defaultOwnPackagesFollowCurrentApplicationId() {
        assertTrue(ScreenRepresentationEngine.DEFAULT_OWN_PACKAGES.contains(BuildConfig.APPLICATION_ID))
        val otherVariantPackage = if (BuildConfig.PUBLIC_BETA) "org.mobileagent.v2.app" else "work.abel.beta"
        assertFalse(ScreenRepresentationEngine.DEFAULT_OWN_PACKAGES.contains(otherVariantPackage))
        assertEquals(setOf(BuildConfig.APPLICATION_ID), ScreenRepresentationEngine.DEFAULT_OWN_PACKAGES)
    }
}
