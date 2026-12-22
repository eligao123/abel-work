package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.terminal.PolicyDecision
import org.mobileagent.v2.app.terminal.WorkstationPolicyGate
import org.mobileagent.v2.app.terminal.WorkstationRiskTier
import org.mobileagent.v2.app.terminal.WorkstationToolCall

class MarsAutonomyPolicyTest {

    @Test
    fun resolveEffectiveRespectsElderCareDevToolsAndFullAccessTtl() {
        // Elder Care locks to SUPERVISED unconditionally
        assertEquals(
            MarsAutonomyLevel.SUPERVISED,
            MarsAutonomyResolver.resolveEffective(
                configured = MarsAutonomyLevel.FULL_ACCESS,
                fullAccessExpiresAtMs = 999_999L,
                sessionFullAccessActive = true,
                nowMs = 1_000L,
                developerToolsEnabled = true,
                elderCare = true,
            ),
        )
        assertEquals(
            MarsAutonomyLevel.SUPERVISED,
            MarsAutonomyResolver.resolveEffective(
                configured = MarsAutonomyLevel.AUTO,
                fullAccessExpiresAtMs = 0L,
                sessionFullAccessActive = false,
                nowMs = 1_000L,
                developerToolsEnabled = true,
                elderCare = true,
            ),
        )

        // Turning off developerToolsEnabled drops FULL_ACCESS back to SUPERVISED
        assertEquals(
            MarsAutonomyLevel.SUPERVISED,
            MarsAutonomyResolver.resolveEffective(
                configured = MarsAutonomyLevel.FULL_ACCESS,
                fullAccessExpiresAtMs = 999_999L,
                sessionFullAccessActive = true,
                nowMs = 1_000L,
                developerToolsEnabled = false,
                elderCare = false,
            ),
        )

        // Timed FULL_ACCESS stays active before expiry, falls back to AUTO after expiry
        assertEquals(
            MarsAutonomyLevel.FULL_ACCESS,
            MarsAutonomyResolver.resolveEffective(
                configured = MarsAutonomyLevel.FULL_ACCESS,
                fullAccessExpiresAtMs = 10_000L,
                sessionFullAccessActive = false,
                nowMs = 5_000L,
                developerToolsEnabled = true,
                elderCare = false,
            ),
        )
        assertEquals(
            1,
            MarsAutonomyResolver.remainingMinutes(fullAccessExpiresAtMs = 10_000L, nowMs = 5_000L),
        )
        assertEquals(
            MarsAutonomyLevel.AUTO,
            MarsAutonomyResolver.resolveEffective(
                configured = MarsAutonomyLevel.FULL_ACCESS,
                fullAccessExpiresAtMs = 10_000L,
                sessionFullAccessActive = false,
                nowMs = 10_000L,
                developerToolsEnabled = true,
                elderCare = false,
            ),
        )
        assertNull(MarsAutonomyResolver.remainingMinutes(fullAccessExpiresAtMs = 10_000L, nowMs = 10_000L))

        // Session-only FULL_ACCESS stays active while in-memory flag true, resets on cold start (false) -> AUTO
        assertEquals(
            MarsAutonomyLevel.FULL_ACCESS,
            MarsAutonomyResolver.resolveEffective(
                configured = MarsAutonomyLevel.FULL_ACCESS,
                fullAccessExpiresAtMs = FullAccessDuration.SESSION_ONLY.durationMs,
                sessionFullAccessActive = true,
                nowMs = 5_000L,
                developerToolsEnabled = true,
                elderCare = false,
            ),
        )
        assertEquals(
            MarsAutonomyLevel.AUTO,
            MarsAutonomyResolver.resolveEffective(
                configured = MarsAutonomyLevel.FULL_ACCESS,
                fullAccessExpiresAtMs = FullAccessDuration.SESSION_ONLY.durationMs,
                sessionFullAccessActive = false,
                nowMs = 5_000L,
                developerToolsEnabled = true,
                elderCare = false,
            ),
        )
    }

    @Test
    fun applyGuiAutonomyToGoalAppendsDirectivesIdempotently() {
        assertEquals(
            "帮我点冰美式",
            MarsAutonomyResolver.applyGuiAutonomyToGoal("帮我点冰美式", MarsAutonomyLevel.SUPERVISED, isPurchase = true),
        )

        val autoPurchase = MarsAutonomyResolver.applyGuiAutonomyToGoal(
            "帮我点冰美式",
            MarsAutonomyLevel.AUTO,
            isPurchase = true,
        )
        assertTrue("[AUTONOMY=AUTO]" in autoPurchase)
        assertTrue("send user-specified messages directly" in autoPurchase)
        assertFalse("PREF_HIGHEST_RATING_AUTO" in autoPurchase || "PREF_SYSTEM_RECOMMENDED_SKU" in autoPurchase)

        // Calling again doesn't duplicate markers
        val twice = MarsAutonomyResolver.applyGuiAutonomyToGoal(autoPurchase, MarsAutonomyLevel.AUTO, isPurchase = true)
        assertEquals(autoPurchase, twice)

        val nonPurchaseFull = MarsAutonomyResolver.applyGuiAutonomyToGoal(
            "给张三发微信说今晚七点开会",
            MarsAutonomyLevel.FULL_ACCESS,
            isPurchase = false,
        )
        assertFalse("PREF_HIGHEST_RATING_AUTO" in nonPurchaseFull)
        assertTrue("[AUTONOMY=FULL_ACCESS]" in nonPurchaseFull)
    }

    @Test
    fun workstationAutonomyEvaluatorEnforces3ATierRulesAndPermanentRedlines() {
        val l2CmdDecision = PolicyDecision(WorkstationRiskTier.L2_HUMAN_APPROVAL, "SHELL_METACHAR_L2", "compound")
        val freeCmdDecision = PolicyDecision(WorkstationRiskTier.L2_HUMAN_APPROVAL, "FREE_SHELL_COMMAND_L2", "free")
        val highRiskCmdDecision = PolicyDecision(WorkstationRiskTier.L2_HUMAN_APPROVAL, "HIGH_RISK_COMMAND_L2", "high")
        val taintDecision = PolicyDecision(WorkstationRiskTier.L2_HUMAN_APPROVAL, "TAINT_ESCALATED_COMMAND", "taint", taintEscalated = true)
        val protectedDecision = PolicyDecision(WorkstationRiskTier.L2_HUMAN_APPROVAL, "PROTECTED_PATH_WRITE", "protected")

        // 1. SUPERVISED never auto-approves L2
        assertFalse(
            WorkstationAutonomyEvaluator.evaluate(
                MarsAutonomyLevel.SUPERVISED,
                WorkstationToolCall("run_command", mapOf("command" to "mkdir -p demo && python3 -m py_compile demo/app.py")),
                l2CmdDecision,
                sessionTaintLocked = false,
            ).autoApprove,
        )

        // 2. AUTO (3A): allows safe workspace-local dev compound commands and git local commits
        for (safeCmd in listOf(
            "mkdir -p demo/src && python3 -m py_compile demo/src/app.py",
            "cp demo/a.py demo/b.py && echo done > demo/out.log",
            "git add demo/a.py && git commit -m \"feat: init\"",
            "./gradlew test && echo ok",
        )) {
            val res = WorkstationAutonomyEvaluator.evaluate(
                MarsAutonomyLevel.AUTO,
                WorkstationToolCall("run_command", mapOf("command" to safeCmd)),
                l2CmdDecision,
                sessionTaintLocked = false,
            )
            assertTrue(res.autoApprove, "Expected AUTO to approve '$safeCmd' cleanly, got: $res")
        }

        // 3. AUTO (3A): still requires L2 confirmation for pip/npm/pkg install, curl, rm, bash, or escaping paths
        for (needsManualInAuto in listOf(
            "pip install requests",
            "npm install express",
            "curl https://example.com/data.json",
            "rm -rf demo/build",
            "bash -c \"ls\"",
            "cp demo/a.py ../outside.py",
            "cat ~/.ssh/id_rsa",
            "echo $(id)",
        )) {
            val res = WorkstationAutonomyEvaluator.evaluate(
                MarsAutonomyLevel.AUTO,
                WorkstationToolCall("run_command", mapOf("command" to needsManualInAuto)),
                freeCmdDecision,
                sessionTaintLocked = false,
            )
            assertFalse(res.autoApprove, "Expected AUTO to require L2 approval for '$needsManualInAuto'")
        }

        // 4. FULL_ACCESS: approves network/package/cleanup commands inside workspace...
        assertTrue(
            WorkstationAutonomyEvaluator.evaluate(
                MarsAutonomyLevel.FULL_ACCESS,
                WorkstationToolCall("run_command", mapOf("command" to "pip install requests")),
                highRiskCmdDecision,
                sessionTaintLocked = false,
            ).autoApprove,
        )
        assertTrue(
            WorkstationAutonomyEvaluator.evaluate(
                MarsAutonomyLevel.FULL_ACCESS,
                WorkstationToolCall("run_command", mapOf("command" to "curl https://example.com")),
                highRiskCmdDecision,
                sessionTaintLocked = false,
            ).autoApprove,
        )

        // 5. ...but NEVER bypasses Gate 1 taint locks, protected security files, sensitive assets, or catastrophic commands!
        assertFalse(
            WorkstationAutonomyEvaluator.evaluate(
                MarsAutonomyLevel.FULL_ACCESS,
                WorkstationToolCall("run_command", mapOf("command" to "ls")),
                taintDecision,
                sessionTaintLocked = true,
            ).autoApprove,
        )
        assertFalse(
            WorkstationAutonomyEvaluator.evaluate(
                MarsAutonomyLevel.FULL_ACCESS,
                WorkstationToolCall("apply_patch", mapOf("path" to "Gate2ActionVerifier.kt")),
                protectedDecision,
                sessionTaintLocked = false,
            ).autoApprove,
        )
        for (catastrophic in listOf(
            "sudo rm -rf /",
            "su -c id",
            "dd if=/dev/zero of=/dev/block/sda",
            "rm -rf /data/local/tmp",
            "cat .env",
        )) {
            assertFalse(
                WorkstationAutonomyEvaluator.evaluate(
                    MarsAutonomyLevel.FULL_ACCESS,
                    WorkstationToolCall("run_command", mapOf("command" to catastrophic)),
                    highRiskCmdDecision,
                    sessionTaintLocked = false,
                ).autoApprove,
                "FULL_ACCESS must NEVER auto-approve '$catastrophic'",
            )
        }
        // HARD_DENY never auto-approved
        assertFalse(
            WorkstationAutonomyEvaluator.evaluate(
                MarsAutonomyLevel.FULL_ACCESS,
                WorkstationToolCall("read_file", mapOf("path" to "../secret")),
                PolicyDecision(WorkstationRiskTier.HARD_DENY, "OUTSIDE_WORKSPACE_JAIL", "denied"),
                sessionTaintLocked = false,
            ).autoApprove,
        )
    }
}
