package org.mobileagent.v2.app.managed

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ManagedPhonePolicyTest {
    private val baseNow = 1_000_000L
    private val activeExpires = baseNow + 60_000L
    private val allowedPackage = "com.example.chat"

    private fun activeState(
        tier: ManagedPhoneTier = ManagedPhoneTier.L1_WHITELIST_AGENT,
        packages: Set<String> = setOf(allowedPackage),
        actions: Set<ManagedActionKind> = setOf(ManagedActionKind.SEND_MESSAGE),
        elderCare: Boolean = false,
        emergencyStopKilled: Boolean = false,
        nowMs: Long = baseNow,
        expiresAtMs: Long = activeExpires,
        consecutiveFailures: Int = 0,
        maxConsecutiveFailures: Int = ManagedPhoneGate.DEFAULT_MAX_CONSECUTIVE_FAILURES,
        sessionTaintLocked: Boolean = false,
    ) = ManagedPhoneGateState(
        tier = tier,
        allowedPackages = packages,
        allowedActions = actions,
        elderCare = elderCare,
        emergencyStopKilled = emergencyStopKilled,
        nowMs = nowMs,
        expiresAtMs = expiresAtMs,
        consecutiveFailures = consecutiveFailures,
        maxConsecutiveFailures = maxConsecutiveFailures,
        sessionTaintLocked = sessionTaintLocked,
    )

    private fun request(
        kind: ManagedActionKind = ManagedActionKind.NOTIFICATION_TRIAGE,
        pkg: String = allowedPackage,
        unknownContactOutbound: Boolean = false,
        secureWindowActive: Boolean = false,
        humanCheckRequired: Boolean = false,
        otpOrAuthenticatorContext: Boolean = false,
    ) = ManagedActionRequest(
        actionKind = kind,
        targetPackage = pkg,
        unknownContactOutbound = unknownContactOutbound,
        secureWindowActive = secureWindowActive,
        humanCheckRequired = humanCheckRequired,
        otpOrAuthenticatorContext = otpOrAuthenticatorContext,
    )

    @Test
    fun `defaults are fail closed and stored tiers fall back to off`() {
        assertEquals(ManagedPhoneTier.OFF, ManagedPhoneConfig.SAFE_DEFAULT.tier)
        assertEquals(0L, ManagedPhoneConfig.SAFE_DEFAULT.expiresAtMs)
        assertTrue(ManagedPhoneConfig.SAFE_DEFAULT.allowedPackages.isEmpty())
        assertTrue(ManagedPhoneConfig.SAFE_DEFAULT.allowedActions.isEmpty())

        assertEquals(ManagedPhoneTier.OFF, ManagedPhoneTier.fromStoredValue(null))
        assertEquals(ManagedPhoneTier.OFF, ManagedPhoneTier.fromStoredValue(""))
        assertEquals(ManagedPhoneTier.OFF, ManagedPhoneTier.fromStoredValue("L2_UNLIMITED"))
        ManagedPhoneTier.entries.forEach { tier ->
            assertEquals(tier, ManagedPhoneTier.fromStoredValue(tier.name))
        }
        assertFalse(ManagedPhoneTier.OFF.isActive)
        assertTrue(ManagedPhoneTier.L0_READ_ONLY_BUTLER.isActive)
        assertTrue(ManagedPhoneTier.L1_WHITELIST_AGENT.isActive)
    }

    @Test
    fun `action kinds separate read only whitelistable and permanently prohibited`() {
        assertEquals(
            setOf(
                ManagedActionKind.NOTIFICATION_TRIAGE,
                ManagedActionKind.CROSS_APP_LOOKUP,
                ManagedActionKind.SPACE_SUMMARY,
            ),
            ManagedActionKind.readOnlyKinds,
        )
        assertEquals(
            setOf(
                ManagedActionKind.SEND_MESSAGE,
                ManagedActionKind.FILL_FORM,
                ManagedActionKind.BOOK_SERVICE,
                ManagedActionKind.SUBMIT_ORDER,
            ),
            ManagedActionKind.whitelistableMutatingKinds,
        )
        val prohibited = setOf(
            ManagedActionKind.PAYMENT_TRANSFER,
            ManagedActionKind.OTP_OR_2FA,
            ManagedActionKind.HUMAN_CHECK_BYPASS,
            ManagedActionKind.INSTALL_OR_UNINSTALL_APP,
            ManagedActionKind.MANAGE_PERMISSION_OR_SECURITY,
        )
        forbidden@ for (kind in ManagedActionKind.entries) {
            if (kind in prohibited) {
                assertTrue(kind.permanentlyProhibited, "${kind.name} must be permanently prohibited")
                assertTrue(kind.mutating, "${kind.name} must be mutating")
                assertFalse(kind in ManagedActionKind.whitelistableMutatingKinds)
            } else {
                assertFalse(kind.permanentlyProhibited, "${kind.name} must be whitelistable")
            }
        }
        assertNull(ManagedActionKind.fromStoredValue(null))
        assertNull(ManagedActionKind.fromStoredValue("UNKNOWN"))
        ManagedActionKind.entries.forEach { kind ->
            assertEquals(kind, ManagedActionKind.fromStoredValue(kind.name))
        }
    }

    @Test
    fun `config normalization strips invalid packages read only and prohibited actions`() {
        val normalized = ManagedPhoneConfig(
            tier = ManagedPhoneTier.L1_WHITELIST_AGENT,
            expiresAtMs = 4_000L,
            allowedPackages = setOf("  $allowedPackage  ", "not a package", "", "com.example.todo"),
            allowedActions = setOf(
                ManagedActionKind.SEND_MESSAGE,
                ManagedActionKind.FILL_FORM,
                ManagedActionKind.NOTIFICATION_TRIAGE,
                ManagedActionKind.PAYMENT_TRANSFER,
                ManagedActionKind.OTP_OR_2FA,
                ManagedActionKind.HUMAN_CHECK_BYPASS,
                ManagedActionKind.INSTALL_OR_UNINSTALL_APP,
                ManagedActionKind.MANAGE_PERMISSION_OR_SECURITY,
            ),
        ).normalized()

        assertEquals(ManagedPhoneTier.L1_WHITELIST_AGENT, normalized.tier)
        assertEquals(4_000L, normalized.expiresAtMs)
        assertEquals(setOf(allowedPackage, "com.example.todo"), normalized.allowedPackages)
        assertEquals(
            setOf(ManagedActionKind.SEND_MESSAGE, ManagedActionKind.FILL_FORM),
            normalized.allowedActions,
        )

        val offWithExpiry = ManagedPhoneConfig(
            tier = ManagedPhoneTier.OFF,
            expiresAtMs = 99_000L,
            allowedPackages = setOf(allowedPackage),
        ).normalized()
        assertEquals(0L, offWithExpiry.expiresAtMs)
        assertEquals(setOf(allowedPackage), offWithExpiry.allowedPackages)

        val negativeExpiry = ManagedPhoneConfig(
            tier = ManagedPhoneTier.L0_READ_ONLY_BUTLER,
            expiresAtMs = -5L,
        ).normalized()
        assertEquals(0L, negativeExpiry.expiresAtMs)
    }

    @Test
    fun `package classifier fails closed for financial authenticator system control and malformed names`() {
        assertEquals(ManagedPackageClass.NORMAL, ManagedPackageClassifier.classify("com.example.gallery"))
        assertEquals(ManagedPackageClass.NORMAL, ManagedPackageClassifier.classify("org.mobileagent.v2"))

        val financial = listOf(
            "com.tencent.mm",
            "com.tencent.xin",
            "com.eg.android.AlipayGphone",
            "com.unionpay",
            "com.icbc.mobilebank",
            "com.chase.bank",
            "com.example.wallet",
            "com.example.pay",
            "com.example.payment.app",
        )
        for (pkg in financial) {
            assertEquals(ManagedPackageClass.FINANCIAL, ManagedPackageClassifier.classify(pkg), pkg)
        }

        val authenticators = listOf(
            "com.google.android.apps.authenticator2",
            "com.microsoft.authenticator",
            "com.authy.authy",
            "com.azure.authenticator",
            "org.fedorahosted.freeotp",
            "com.example.otp",
            "com.example.totp.app",
        )
        for (pkg in authenticators) {
            assertEquals(ManagedPackageClass.AUTHENTICATOR, ManagedPackageClassifier.classify(pkg), pkg)
        }

        val systemControl = listOf(
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.android.permissioncontroller",
            "com.android.settings",
            "com.android.vending",
            "com.example.securitycenter",
            "com.example.installer.app",
        )
        for (pkg in systemControl) {
            assertEquals(ManagedPackageClass.SYSTEM_CONTROL, ManagedPackageClassifier.classify(pkg), pkg)
        }

        val malformed = listOf("", " ", "not a package", "com..bad", "123.com.example", "single", "com.example.bad-name")
        for (pkg in malformed) {
            assertFalse(ManagedPackageClassifier.isValidPackageName(pkg), "expected invalid: $pkg")
            assertEquals(ManagedPackageClass.SYSTEM_CONTROL, ManagedPackageClassifier.classify(pkg), pkg)
        }
        assertNull(ManagedPackageClassifier.normalizePackageName("a".repeat(129)))
        assertEquals("com.example.chat", ManagedPackageClassifier.normalizePackageName("  com.example.chat  "))
        assertNull(ManagedPackageClassifier.normalizePackageName("   "))
    }

    @Test
    fun `environment red lines fail closed in strict priority order`() {
        val readOnly = request(kind = ManagedActionKind.NOTIFICATION_TRIAGE)

        val elderDominates = activeState(
            tier = ManagedPhoneTier.OFF,
            elderCare = true,
            emergencyStopKilled = true,
            sessionTaintLocked = true,
            consecutiveFailures = 3,
            expiresAtMs = baseNow - 1L,
        )
        assertEquals(
            ManagedGateResult(ManagedGateDecision.DENY, ManagedGateReason.ELDER_CARE_LOCKED),
            ManagedPhoneGate.evaluate(elderDominates, readOnly),
        )
        assertEquals(
            ManagedGateResult(ManagedGateDecision.DENY, ManagedGateReason.ELDER_CARE_LOCKED),
            ManagedPhoneGate.environmentDecision(elderDominates),
        )

        val estopDominates = activeState(
            tier = ManagedPhoneTier.OFF,
            emergencyStopKilled = true,
            sessionTaintLocked = true,
            consecutiveFailures = 3,
            expiresAtMs = baseNow - 1L,
        )
        assertEquals(
            ManagedGateResult(ManagedGateDecision.DENY, ManagedGateReason.ESTOP_KILLED),
            ManagedPhoneGate.evaluate(estopDominates, readOnly),
        )

        val taintDominates = activeState(
            tier = ManagedPhoneTier.OFF,
            sessionTaintLocked = true,
            consecutiveFailures = 3,
            expiresAtMs = baseNow - 1L,
        )
        assertEquals(
            ManagedGateResult(ManagedGateDecision.DENY, ManagedGateReason.GATE1_TAINT_LOCKED),
            ManagedPhoneGate.evaluate(taintDominates, readOnly),
        )

        val breakerDominates = activeState(
            tier = ManagedPhoneTier.OFF,
            consecutiveFailures = 3,
            expiresAtMs = baseNow - 1L,
        )
        assertEquals(
            ManagedGateResult(ManagedGateDecision.DENY, ManagedGateReason.CIRCUIT_BREAKER_OPEN),
            ManagedPhoneGate.evaluate(breakerDominates, readOnly),
        )

        val expiredActive = activeState(expiresAtMs = baseNow)
        assertEquals(
            ManagedGateResult(ManagedGateDecision.DENY, ManagedGateReason.SESSION_EXPIRED),
            ManagedPhoneGate.evaluate(expiredActive, readOnly),
        )

        val offState = activeState(tier = ManagedPhoneTier.OFF, expiresAtMs = 0L)
        assertEquals(
            ManagedGateResult(ManagedGateDecision.DENY, ManagedGateReason.TIER_OFF),
            ManagedPhoneGate.evaluate(offState, readOnly),
        )

        val healthy = activeState()
        assertEquals(
            ManagedGateResult(ManagedGateDecision.ALLOW, ManagedGateReason.ALLOWED_READ_ONLY),
            ManagedPhoneGate.environmentDecision(healthy),
        )
    }

    @Test
    fun `circuit breaker threshold and session expirry are enforced`() {
        val readOnly = request(kind = ManagedActionKind.NOTIFICATION_TRIAGE)
        assertEquals(
            ManagedGateDecision.ALLOW,
            ManagedPhoneGate.evaluate(
                activeState(consecutiveFailures = 2, maxConsecutiveFailures = 3),
                readOnly,
            ).decision,
        )
        assertEquals(
            ManagedGateReason.CIRCUIT_BREAKER_OPEN,
            ManagedPhoneGate.evaluate(
                activeState(consecutiveFailures = 3, maxConsecutiveFailures = 3),
                readOnly,
            ).reason,
        )
        assertEquals(
            ManagedGateReason.CIRCUIT_BREAKER_OPEN,
            ManagedPhoneGate.evaluate(
                activeState(consecutiveFailures = 2, maxConsecutiveFailures = 2),
                readOnly,
            ).reason,
        )
        // A zero/negative configured limit is clamped to one (fail-closed).
        assertEquals(
            ManagedGateReason.CIRCUIT_BREAKER_OPEN,
            ManagedPhoneGate.evaluate(
                activeState(consecutiveFailures = 1, maxConsecutiveFailures = 0),
                readOnly,
            ).reason,
        )

        assertTrue(ManagedPhoneGate.isExpired(0L, 0L))
        assertTrue(ManagedPhoneGate.isExpired(-10L, 0L))
        assertTrue(ManagedPhoneGate.isExpired(100L, 100L))
        assertTrue(ManagedPhoneGate.isExpired(100L, 101L))
        assertFalse(ManagedPhoneGate.isExpired(100L, 99L))
        assertEquals(
            ManagedGateReason.SESSION_EXPIRED,
            ManagedPhoneGate.evaluate(activeState(nowMs = activeExpires), readOnly).reason,
        )
        assertEquals(
            ManagedGateReason.SESSION_EXPIRED,
            ManagedPhoneGate.evaluate(activeState(nowMs = baseNow, expiresAtMs = 0L), readOnly).reason,
        )
    }

    @Test
    fun `L0 allows only read-only actions and escalates every mutation to a human`() {
        val state = activeState(
            tier = ManagedPhoneTier.L0_READ_ONLY_BUTLER,
            packages = setOf(allowedPackage),
            actions = setOf(ManagedActionKind.SEND_MESSAGE),
        )
        for (kind in ManagedActionKind.readOnlyKinds) {
            val result = ManagedPhoneGate.evaluate(state, request(kind = kind))
            assertEquals(ManagedGateDecision.ALLOW, result.decision)
            assertEquals(ManagedGateReason.ALLOWED_READ_ONLY, result.reason)
            assertTrue(result.allowed)
        }
        for (kind in ManagedActionKind.whitelistableMutatingKinds) {
            val result = ManagedPhoneGate.evaluate(state, request(kind = kind))
            assertEquals(ManagedGateDecision.REQUIRE_HUMAN_APPROVAL, result.decision)
            assertEquals(ManagedGateReason.L0_MUTATING_REQUIRES_HUMAN, result.reason)
            assertTrue(result.requiresHumanApproval)
            assertFalse(result.allowed)
        }
    }

    @Test
    fun `L1 requires both package and action whitelists`() {
        val state = activeState(
            tier = ManagedPhoneTier.L1_WHITELIST_AGENT,
            packages = setOf(allowedPackage),
            actions = setOf(ManagedActionKind.SEND_MESSAGE),
        )
        val allowed = ManagedPhoneGate.evaluate(state, request(kind = ManagedActionKind.SEND_MESSAGE))
        assertEquals(ManagedGateDecision.ALLOW, allowed.decision)
        assertEquals(ManagedGateReason.ALLOWED_WHITELISTED, allowed.reason)

        val packageMissing = ManagedPhoneGate.evaluate(
            state,
            request(kind = ManagedActionKind.SEND_MESSAGE, pkg = "com.example.other"),
        )
        assertEquals(ManagedGateDecision.REQUIRE_HUMAN_APPROVAL, packageMissing.decision)
        assertEquals(ManagedGateReason.PACKAGE_NOT_IN_WHITELIST, packageMissing.reason)

        val actionMissing = ManagedPhoneGate.evaluate(
            state,
            request(kind = ManagedActionKind.FILL_FORM, pkg = allowedPackage),
        )
        assertEquals(ManagedGateDecision.REQUIRE_HUMAN_APPROVAL, actionMissing.decision)
        assertEquals(ManagedGateReason.ACTION_NOT_IN_WHITELIST, actionMissing.reason)

        val emptyWhitelist = activeState(
            tier = ManagedPhoneTier.L1_WHITELIST_AGENT,
            packages = emptySet(),
            actions = emptySet(),
        )
        assertEquals(
            ManagedGateReason.PACKAGE_NOT_IN_WHITELIST,
            ManagedPhoneGate.evaluate(emptyWhitelist, request(kind = ManagedActionKind.SEND_MESSAGE)).reason,
        )
        // Read-only actions never need whitelisting in either active tier.
        assertEquals(
            ManagedGateDecision.ALLOW,
            ManagedPhoneGate.evaluate(emptyWhitelist, request(kind = ManagedActionKind.CROSS_APP_LOOKUP)).decision,
        )
    }

    @Test
    fun `permanently prohibited actions are denied even when whitelisted`() {
        val prohibited = ManagedActionKind.entries.filter { it.permanentlyProhibited }
        assertEquals(5, prohibited.size)
        val state = activeState(
            tier = ManagedPhoneTier.L1_WHITELIST_AGENT,
            packages = setOf(allowedPackage),
            actions = prohibited.toSet(),
        )
        for (kind in prohibited) {
            val result = ManagedPhoneGate.evaluate(state, request(kind = kind, pkg = allowedPackage))
            assertEquals(ManagedGateDecision.DENY, result.decision, kind.name)
            assertEquals(ManagedGateReason.PROHIBITED_ACTION_KIND, result.reason, kind.name)
            assertTrue(result.denied)
        }
    }

    @Test
    fun `sensitive packages contexts windows and contacts are denied fail closed`() {
        val state = activeState(
            tier = ManagedPhoneTier.L1_WHITELIST_AGENT,
            packages = setOf(
                "com.tencent.mm",
                "com.example.auth.otp.app",
                "com.android.settings",
                allowedPackage,
            ),
            actions = setOf(
                ManagedActionKind.SEND_MESSAGE,
                ManagedActionKind.FILL_FORM,
                ManagedActionKind.BOOK_SERVICE,
                ManagedActionKind.SUBMIT_ORDER,
            ),
        )
        val readOnly = ManagedActionKind.NOTIFICATION_TRIAGE
        val send = ManagedActionKind.SEND_MESSAGE

        val invalidPackage = ManagedPhoneGate.evaluate(state, request(kind = readOnly, pkg = "not a package"))
        assertEquals(ManagedGateDecision.DENY, invalidPackage.decision)
        assertEquals(ManagedGateReason.INVALID_TARGET_PACKAGE, invalidPackage.reason)

        val secureWindow = ManagedPhoneGate.evaluate(
            state,
            request(kind = readOnly, secureWindowActive = true),
        )
        assertEquals(ManagedGateDecision.DENY, secureWindow.decision)
        assertEquals(ManagedGateReason.PROHIBITED_SECURE_WINDOW, secureWindow.reason)

        val humanCheck = ManagedPhoneGate.evaluate(
            state,
            request(kind = readOnly, humanCheckRequired = true),
        )
        assertEquals(ManagedGateDecision.DENY, humanCheck.decision)
        assertEquals(ManagedGateReason.PROHIBITED_HUMAN_CHECK, humanCheck.reason)

        val otpContext = ManagedPhoneGate.evaluate(
            state,
            request(kind = readOnly, otpOrAuthenticatorContext = true),
        )
        assertEquals(ManagedGateDecision.DENY, otpContext.decision)
        assertEquals(ManagedGateReason.PROHIBITED_OTP_CONTEXT, otpContext.reason)

        for (kind in listOf(readOnly, send)) {
            val financial = ManagedPhoneGate.evaluate(state, request(kind = kind, pkg = "com.tencent.mm"))
            assertEquals(ManagedGateDecision.DENY, financial.decision)
            assertEquals(ManagedGateReason.PROHIBITED_FINANCIAL_APP, financial.reason)

            val authenticator = ManagedPhoneGate.evaluate(
                state,
                request(kind = kind, pkg = "com.example.auth.otp.app"),
            )
            assertEquals(ManagedGateDecision.DENY, authenticator.decision)
            assertEquals(ManagedGateReason.PROHIBITED_AUTHENTICATOR_APP, authenticator.reason)

            val systemControl = ManagedPhoneGate.evaluate(
                state,
                request(kind = kind, pkg = "com.android.settings"),
            )
            assertEquals(ManagedGateDecision.DENY, systemControl.decision)
            assertEquals(ManagedGateReason.PROHIBITED_SYSTEM_CONTROL_APP, systemControl.reason)
        }

        val unknownContact = ManagedPhoneGate.evaluate(
            state,
            request(kind = send, unknownContactOutbound = true),
        )
        assertEquals(ManagedGateDecision.DENY, unknownContact.decision)
        assertEquals(ManagedGateReason.UNKNOWN_CONTACT_OUTBOUND, unknownContact.reason)

        // Read-only lookups are not outbound messages, so the flag is irrelevant there.
        val readOnlyWithFlag = ManagedPhoneGate.evaluate(
            state,
            request(kind = readOnly, unknownContactOutbound = true),
        )
        assertEquals(ManagedGateDecision.ALLOW, readOnlyWithFlag.decision)
        assertEquals(ManagedGateReason.ALLOWED_READ_ONLY, readOnlyWithFlag.reason)
    }

    @Test
    fun `gate result helper properties mirror decisions`() {
        val allowed = ManagedGateResult(ManagedGateDecision.ALLOW, ManagedGateReason.ALLOWED_READ_ONLY)
        assertTrue(allowed.allowed)
        assertFalse(allowed.requiresHumanApproval)
        assertFalse(allowed.denied)

        val human = ManagedGateResult(ManagedGateDecision.REQUIRE_HUMAN_APPROVAL, ManagedGateReason.L0_MUTATING_REQUIRES_HUMAN)
        assertFalse(human.allowed)
        assertTrue(human.requiresHumanApproval)
        assertFalse(human.denied)

        val denied = ManagedGateResult(ManagedGateDecision.DENY, ManagedGateReason.ESTOP_KILLED)
        assertFalse(denied.allowed)
        assertFalse(denied.requiresHumanApproval)
        assertTrue(denied.denied)
    }
}