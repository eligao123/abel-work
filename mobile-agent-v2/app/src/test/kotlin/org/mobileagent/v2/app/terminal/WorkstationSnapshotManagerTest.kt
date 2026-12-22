package org.mobileagent.v2.app.terminal

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Path

class WorkstationSnapshotManagerTest {

    @Test
    fun snapshotsOriginalAndNewFilesProducesRedGreenDiffAndRollsBackCompletely(@TempDir tempDir: Path) {
        val filesDir = tempDir.resolve("app_files").toFile().apply { mkdirs() }
        val workspace = tempDir.resolve("workspace").toFile().apply { mkdirs() }

        val existingFile = File(workspace, "src/Calc.kt").apply {
            parentFile?.mkdirs()
            writeText("fun add(a: Int, b: Int): Int {\n    return a - b\n}\n", StandardCharsets.UTF_8)
        }
        val originalBytes = existingFile.readBytes()

        val manager = WorkstationSnapshotManager(filesDir)
        val gate = WorkstationPolicyGate(workspace)
        val runId = "run_snapshot_01"

        // 1. Patch existing file
        val existingResolved = (gate.resolveWorkspacePath("src/Calc.kt") as PathCheckResult.Allowed).resolved
        val res1 = manager.applyPatchWithSnapshot(
            runId = runId,
            resolved = existingResolved,
            oldText = "return a - b",
            newText = "return a + b",
        )
        assertFalse(res1.isNewFile)
        assertEquals(1, res1.diff.addedLines)
        assertEquals(1, res1.diff.removedLines)
        assertTrue(res1.diff.previewLines.any { it.kind == DiffLineKind.REMOVED && it.text.contains("a - b") })
        assertTrue(res1.diff.previewLines.any { it.kind == DiffLineKind.ADDED && it.text.contains("a + b") })
        assertTrue(existingFile.readText(StandardCharsets.UTF_8).contains("return a + b"))

        // 2. Patch same file a second time -> baseline must remain the original pre-run bytes
        manager.applyPatchWithSnapshot(
            runId = runId,
            resolved = existingResolved,
            oldText = "return a + b",
            newText = "return a + b + 0",
        )

        // 3. Create brand-new file
        val newResolved = (gate.resolveWorkspacePath("src/Helper.kt") as PathCheckResult.Allowed).resolved
        val res2 = manager.applyPatchWithSnapshot(
            runId = runId,
            resolved = newResolved,
            fullContent = "object Helper {\n    const val V = 1\n}\n",
        )
        assertTrue(res2.isNewFile)
        assertEquals(3, res2.diff.addedLines)
        assertEquals(0, res2.diff.removedLines)
        assertTrue(newResolved.canonicalFile.isFile)

        val runDiffs = manager.buildRunDiffs(runId, workspace)
        assertEquals(2, runDiffs.size)

        // 4. Ambiguous / missing patch fails cleanly without corrupting file
        assertThrows(TerminalGatewayException::class.java) {
            manager.applyPatchWithSnapshot(
                runId = runId,
                resolved = existingResolved,
                oldText = "NON_EXISTENT_SNIPPET",
                newText = "X",
            )
        }

        // 5. One-click rollback restores exact original bytes and deletes newly created file
        val revertedCount = manager.rollbackRun(runId, workspace)
        assertEquals(2, revertedCount)
        assertArrayEquals(originalBytes, existingFile.readBytes())
        assertFalse(newResolved.canonicalFile.exists())
        assertFalse(manager.hasSnapshot(runId))

        // Verify zero leftover .tmp files anywhere in workspace or snapshots root
        assertEquals(0, countTmpFiles(workspace))
        assertEquals(0, countTmpFiles(filesDir))
    }

    @Test
    fun confirmAndCleanSnapshotKeepsChangesAndLeavesZeroTmpFiles(@TempDir tempDir: Path) {
        val filesDir = tempDir.resolve("app_files").toFile().apply { mkdirs() }
        val workspace = tempDir.resolve("workspace").toFile().apply { mkdirs() }
        val target = File(workspace, "notes.txt").apply { writeText("v1\n", StandardCharsets.UTF_8) }

        val manager = WorkstationSnapshotManager(filesDir)
        val gate = WorkstationPolicyGate(workspace)
        val runId = "run_confirm_01"
        val resolved = (gate.resolveWorkspacePath("notes.txt") as PathCheckResult.Allowed).resolved

        manager.applyPatchWithSnapshot(runId, resolved, oldText = "v1", newText = "v2")
        assertTrue(manager.hasSnapshot(runId))
        assertEquals("v2\n", target.readText(StandardCharsets.UTF_8))

        manager.confirmAndCleanSnapshot(runId)
        assertFalse(manager.hasSnapshot(runId))
        assertEquals("v2\n", target.readText(StandardCharsets.UTF_8))
        assertEquals(0, countTmpFiles(workspace))
        assertEquals(0, countTmpFiles(filesDir))
    }

    private fun countTmpFiles(root: File): Int {
        if (!root.exists()) return 0
        return root.walkTopDown().count { it.isFile && it.name.endsWith(".tmp") }
    }
}
