package org.mobileagent.v2.app.storage

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class WorkspaceStorageManagerTest {
    @TempDir
    lateinit var temp: Path

    private val root get() = temp.resolve("MarsWorkspace")
    private val workspace: WorkspaceStorageManager get() =
        FileWorkspaceStorageManager(root.toFile(), "/sdcard/MarsWorkspace")

    @Test
    fun createsWorkspaceAndRoundTripsFilesAndDirectories() {
        assertEquals(emptyList<WorkspaceEntry>(), workspace.listDirectory())
        val path = "工具/hello.py"
        val program = "def hello():\n    return '你好'\n"
        assertEquals("/sdcard/MarsWorkspace/$path", workspace.writeFile(path, program.toByteArray()))
        assertEquals(program, workspace.readFile(path).bufferedReader().use { it.readText() })
        workspace.writeFile("README.md", "# Mars\n".toByteArray())
        workspace.writeFile(path, "# updated\n".toByteArray())
        assertEquals("# updated\n", workspace.readFile(path).bufferedReader().use { it.readText() })
        assertEquals(listOf(WorkspaceEntry("工具", true), WorkspaceEntry("README.md", false)), workspace.listDirectory())
        assertEquals(listOf(WorkspaceEntry("hello.py", false)), workspace.listDirectory("工具"))
    }

    @Test
    fun concurrentWritesCreateSharedParentsAndLeaveOnlyCompleteFiles() {
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        val contents = listOf("a".repeat(16_000), "b".repeat(32_000))
        try {
            val writes = contents.map { content ->
                executor.submit<String> {
                    check(start.await(5, TimeUnit.SECONDS))
                    workspace.writeFile("nested/script.txt", content.toByteArray())
                }
            }
            start.countDown()
            writes.forEach { assertEquals("/sdcard/MarsWorkspace/nested/script.txt", it.get(5, TimeUnit.SECONDS)) }
            val actual = workspace.readFile("nested/script.txt").bufferedReader().use { it.readText() }
            assertEquals(1, contents.count { it == actual })
            assertEquals(listOf(WorkspaceEntry("script.txt", false)), workspace.listDirectory("nested"))
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun rejectsAbsolutePathsAndTraversalBeforeCreatingAnything() {
        val outside = temp.resolve("outside.txt").toFile().apply { writeText("outside") }
        for (path in listOf("../outside.txt", "src/../../outside.txt", "src/../ok.txt", outside.toString(), "C:\\outside.txt")) {
            assertDenied(path)
        }
        assertEquals("outside", outside.readText())
        assertFalse(Files.exists(root))
    }

    @Test
    fun deniesSensitivePathsForReadsWritesAndListings() {
        Files.createDirectories(root)
        val names = listOf(".env", ".ENV.local", "server.PEM", "auth.Key", "appSecrets.json", "CredentialCache")
        for (name in names) {
            val sensitive = root.resolve(name).toFile().apply { writeText("protected") }
            assertDenied(name)
            assertDenied("$name/file.txt")
            assertEquals("protected", sensitive.readText())
        }
        assertEquals(emptyList<WorkspaceEntry>(), workspace.listDirectory())
    }

    @Test
    fun refusesLinksToOutsideFilesAndSensitiveFilesInsideWorkspace() {
        Files.createDirectories(root)
        val outside = temp.resolve("outside.txt").toFile().apply { writeText("outside") }
        val scoped = root.resolve(".env").toFile().apply { writeText("protected") }
        Files.createSymbolicLink(root.resolve("outside.txt"), outside.toPath())
        Files.createSymbolicLink(root.resolve("config.txt"), scoped.toPath())
        Files.createSymbolicLink(root.resolve("outside"), temp)
        assertDenied("outside.txt")
        assertDenied("config.txt")
        assertDenied("outside/outside.txt")
        assertThrows(IllegalArgumentException::class.java) { workspace.listDirectory("outside") }
        assertEquals(emptyList<WorkspaceEntry>(), workspace.listDirectory())
        assertEquals("outside", outside.readText())
        assertEquals("protected", scoped.readText())
    }

    @Test
    fun refusesSymlinkAtWorkspaceRoot() {
        val elsewhere = Files.createDirectory(temp.resolve("elsewhere"))
        Files.createSymbolicLink(root, elsewhere)
        assertDenied("code.kt")
        assertThrows(IllegalArgumentException::class.java) { workspace.listDirectory() }
        assertFalse(Files.exists(elsewhere.resolve("code.kt")))
    }

    @Test
    fun replyDraftsPreserveIndentationAndOfferTheCompleteDocument() {
        val reply = listOf(
            "# 示例",
            "```python",
            "def f():",
            "    return 1",
            "```",
            "~~~~sh",
            "echo hello",
            "~~~~",
        ).joinToString("\n")
        assertEquals(
            listOf(
                WorkspaceDraft("mars-0.py", "def f():\n    return 1\n"),
                WorkspaceDraft("mars-1.sh", "echo hello\n"),
                WorkspaceDraft("mars.md", reply),
            ),
            WorkspaceDraft.fromReply(reply, "mars"),
        )
    }

    private fun assertDenied(path: String) {
        assertThrows(IllegalArgumentException::class.java, { workspace.readFile(path).close() }, path)
        assertThrows(IllegalArgumentException::class.java, { workspace.writeFile(path, byteArrayOf(1)) }, path)
        assertThrows(IllegalArgumentException::class.java, { workspace.listDirectory(path) }, path)
    }
}
