package org.mobileagent.v2.app.terminal

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class WorkstationBootstrapManagerTest {

    @Test
    fun emptyDirectoryReportsNotInstalledWithCompatibilityHints(@TempDir tempDir: Path) {
        val fakeGateway = RecordingTerminalGateway()

        val termuxManager = WorkstationBootstrapManager(
            filesDir = tempDir.toFile(),
            gateway = fakeGateway,
            currentPackageName = WorkstationBootstrapManager.TERMUX_PACKAGE_NAME,
            workstationMode = true,
        )
        val termuxStatus = termuxManager.inspectStatus()
        assertTrue(termuxStatus is BootstrapStatus.NotInstalled)
        assertTrue(termuxStatus.isTermuxPackage)
        assertNull(termuxStatus.compatibilityHint)

        val standardManager = WorkstationBootstrapManager(
            filesDir = tempDir.toFile(),
            gateway = fakeGateway,
            currentPackageName = "org.mobileagent.v2.app",
            workstationMode = false,
        )
        val standardStatus = standardManager.inspectStatus()
        assertTrue(standardStatus is BootstrapStatus.NotInstalled)
        assertFalse(standardStatus.isTermuxPackage)
        assertNotNull(standardStatus.compatibilityHint)
        assertTrue(standardStatus.compatibilityHint!!.contains("org.mobileagent.v2.app"))
    }

    @Test
    fun multiChunk64KbStreamingInstallsAtomicallyAndCreatesPrivateDirs(@TempDir tempDir: Path) {
        // 192 KB + 123 bytes -> forces 4 streaming reads across 64 KB buffer boundaries.
        val payload = ByteArray(WorkstationBootstrapManager.BUFFER_SIZE_BYTES * 3 + 123) { i ->
            ((i * 31) and 0xFF).toByte()
        }
        var capturedZipBytes: ByteArray? = null
        val fakeGateway = RecordingTerminalGateway { zipPath, targetUsrDir ->
            val staged = File(zipPath)
            assertTrue(staged.isFile)
            assertTrue(staged.name.endsWith(".tmp"))
            capturedZipBytes = staged.readBytes()

            // Simulate Rust creating usr/bin/sh with 0700 permissions.
            val binDir = File(targetUsrDir, "bin").apply { mkdirs() }
            val shFile = File(binDir, "sh").apply {
                writeText("#!/bin/sh\necho ok\n")
                setExecutable(true, true)
            }
            assertTrue(shFile.canExecute())

            BootstrapExtractSummary(
                filesExtracted = 42L,
                symlinksCreated = 11L,
                executablesChmodded = 9L,
                totalBytes = 123_456L,
            )
        }

        val manager = WorkstationBootstrapManager(
            filesDir = tempDir.toFile(),
            gateway = fakeGateway,
            currentPackageName = WorkstationBootstrapManager.TERMUX_PACKAGE_NAME,
            workstationMode = true,
            nowEpochMs = { 1_760_000_000_000L },
        )

        val meta = manager.installFromInputStream { ByteArrayInputStream(payload) }
        assertTrue(payload.contentEquals(capturedZipBytes))
        assertEquals(42L, meta.filesExtracted)
        assertEquals(11L, meta.symlinksCreated)
        assertEquals(9L, meta.executablesChmodded)
        assertEquals(123_456L, meta.totalBytes)
        assertEquals(1_760_000_000_000L, meta.installedAtEpochMs)
        assertEquals(WorkstationBootstrapManager.TERMUX_PACKAGE_NAME, meta.packageName)

        // Verify home/, tmp/ exist with 0700 permissions, metadata exists, and zero .tmp remain.
        assertTrue(manager.homeDir.isDirectory)
        assertTrue(manager.tmpDir.isDirectory)
        assertEquals(
            PosixFilePermissions.fromString("rwx------"),
            Files.getPosixFilePermissions(manager.homeDir.toPath()),
        )
        assertEquals(
            PosixFilePermissions.fromString("rwx------"),
            Files.getPosixFilePermissions(manager.tmpDir.toPath()),
        )
        assertTrue(manager.metaFile.isFile)
        val tmpLeftovers = tempDir.toFile().listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
        assertTrue(tmpLeftovers.isEmpty(), "found leftover tmp files: $tmpLeftovers")

        val installed = manager.inspectStatus()
        assertTrue(installed is BootstrapStatus.Installed)
        installed as BootstrapStatus.Installed
        assertEquals(manager.prefixDir.absolutePath, installed.prefixPath)
        assertEquals(File(manager.prefixDir, "bin/sh").absolutePath, installed.shellPath)
        assertEquals(meta, installed.meta)
        assertTrue(installed.isTermuxPackage)
        assertNull(installed.compatibilityHint)
    }

    @Test
    fun installsConfigureDefaultTunaMirrorsAndChosenMirrorLink(@TempDir tempDir: Path) {
        val gateway = RecordingTerminalGateway { _, targetUsrDir ->
            val prefix = File(targetUsrDir)
            File(prefix, "bin/sh").apply { parentFile?.mkdirs(); writeText("#!/bin/sh\n"); setExecutable(true, true) }
            File(prefix, "etc/apt/sources.list.d/x11.list").apply {
                parentFile?.mkdirs()
                writeText("deb https://packages-cf.termux.dev/apt/termux-x11 stable main\n")
            }
            File(prefix, "etc/termux/mirrors/chinese_mainland/mirrors.tuna.tsinghua.edu.cn").apply {
                parentFile?.mkdirs()
                writeText("https://mirrors.tuna.tsinghua.edu.cn/termux/apt\n")
            }
            BootstrapExtractSummary(1L, 0L, 0L, 1L)
        }
        val manager = WorkstationBootstrapManager(
            filesDir = tempDir.toFile(), gateway = gateway,
            currentPackageName = WorkstationBootstrapManager.TERMUX_PACKAGE_NAME,
        )

        manager.installFromInputStream { ByteArrayInputStream(byteArrayOf(1)) }

        assertEquals(
            WorkstationBootstrapManager.TUNA_MAIN_SOURCE,
            File(manager.prefixDir, "etc/apt/sources.list").readText(),
        )
        assertEquals(
            "deb ${WorkstationBootstrapManager.TUNA_TERMUX_BASE_URL}/termux-x11 stable main\n",
            File(manager.prefixDir, "etc/apt/sources.list.d/x11.list").readText(),
        )
        val chosen = File(manager.prefixDir, "etc/termux/mirrors/chosen_mirrors")
        assertTrue(chosen.exists())
        assertEquals("chinese_mainland/mirrors.tuna.tsinghua.edu.cn", Files.readSymbolicLink(chosen.toPath()).toString())
    }

    @Test
    fun mirrorConfigurationPreservesUserSelectedSources(@TempDir tempDir: Path) {
        val gateway = RecordingTerminalGateway { _, targetUsrDir ->
            val prefix = File(targetUsrDir)
            File(prefix, "bin/sh").apply { parentFile?.mkdirs(); writeText("#!/bin/sh\n"); setExecutable(true, true) }
            File(prefix, "etc/apt/sources.list").apply {
                parentFile?.mkdirs()
                writeText("deb https://mirror.example.org/termux stable main\n")
            }
            File(prefix, "etc/apt/sources.list.d/custom.list").apply {
                parentFile?.mkdirs()
                writeText("deb https://mirror.example.org/termux-x11 stable main\n")
            }
            File(prefix, "etc/termux/mirrors/chosen_mirrors").apply {
                parentFile?.mkdirs()
                writeText("user-choice\n")
            }
            BootstrapExtractSummary(1L, 0L, 0L, 1L)
        }
        val manager = WorkstationBootstrapManager(
            filesDir = tempDir.toFile(), gateway = gateway,
            currentPackageName = WorkstationBootstrapManager.TERMUX_PACKAGE_NAME,
        )
        val main = "deb https://mirror.example.org/termux stable main\n"
        val extra = "deb https://mirror.example.org/termux-x11 stable main\n"

        manager.installFromInputStream { ByteArrayInputStream(byteArrayOf(1)) }
        manager.inspectStatus()

        assertEquals(main, File(manager.prefixDir, "etc/apt/sources.list").readText())
        assertEquals(extra, File(manager.prefixDir, "etc/apt/sources.list.d/custom.list").readText())
        assertEquals("user-choice\n", File(manager.prefixDir, "etc/termux/mirrors/chosen_mirrors").readText())
    }

    @Test
    fun exceeding256MbLimitAbortsImmediatelyAndCleansTempFile(@TempDir tempDir: Path) {
        assertEquals(256L * 1024L * 1024L, WorkstationBootstrapManager.DEFAULT_MAX_ZIP_BYTES)

        val fakeGateway = RecordingTerminalGateway()
        // Use a custom 128 KB ceiling and an infinite stream to verify immediate abort + cleanup.
        val testLimit = 128L * 1024L
        val manager = WorkstationBootstrapManager(
            filesDir = tempDir.toFile(),
            gateway = fakeGateway,
            currentPackageName = WorkstationBootstrapManager.TERMUX_PACKAGE_NAME,
            maxZipBytes = testLimit,
        )

        var bytesReadFromStream = 0L
        val oversizedStream = object : InputStream() {
            override fun read(): Int = 0x5A
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                b.fill(0x5A, off, off + len)
                bytesReadFromStream += len.toLong()
                return len
            }
        }

        val err = assertThrows(TerminalGatewayException::class.java) {
            manager.installFromInputStream { oversizedStream }
        }
        assertEquals(TerminalErrorCode.BOOTSTRAP_LIMIT_EXCEEDED, err.code)
        // Must abort right after crossing the limit rather than draining unbounded data.
        assertTrue(bytesReadFromStream <= testLimit + WorkstationBootstrapManager.BUFFER_SIZE_BYTES)
        assertEquals(0, fakeGateway.extractCalls)
        assertFalse(manager.metaFile.exists())
        val tmpLeftovers = tempDir.toFile().listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
        assertTrue(tmpLeftovers.isEmpty(), "expected zero leftover tmp files, found: $tmpLeftovers")
    }

    @Test
    fun rustExtractionFailureCleansTempFileAndDoesNotPersistMeta(@TempDir tempDir: Path) {
        val fakeGateway = RecordingTerminalGateway { _, _ ->
            throw TerminalGatewayException(
                code = TerminalErrorCode.SECURITY_VIOLATION,
                userMessage = "zip-slip rejected",
            )
        }
        val manager = WorkstationBootstrapManager(
            filesDir = tempDir.toFile(),
            gateway = fakeGateway,
            currentPackageName = WorkstationBootstrapManager.TERMUX_PACKAGE_NAME,
        )

        val err = assertThrows(TerminalGatewayException::class.java) {
            manager.installFromInputStream { ByteArrayInputStream("malicious-zip".toByteArray()) }
        }
        assertEquals(TerminalErrorCode.SECURITY_VIOLATION, err.code)
        assertEquals(1, fakeGateway.extractCalls)
        assertFalse(manager.metaFile.exists())
        assertTrue(manager.inspectStatus() is BootstrapStatus.NotInstalled)
        val tmpLeftovers = tempDir.toFile().listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
        assertTrue(tmpLeftovers.isEmpty())
    }

    @Test
    fun buildTermuxEnvironmentReturnsStandardPrefixHomeTmpPathAndLibraryPath(@TempDir tempDir: Path) {
        val manager = WorkstationBootstrapManager(
            filesDir = tempDir.toFile(),
            gateway = RecordingTerminalGateway(),
            currentPackageName = WorkstationBootstrapManager.TERMUX_PACKAGE_NAME,
        )
        val env = manager.buildTermuxEnvironment()
        val expectedPrefix = File(tempDir.toFile(), "usr").absolutePath
        val expectedHome = File(tempDir.toFile(), "home").absolutePath
        val expectedTmp = File(tempDir.toFile(), "tmp").absolutePath

        assertEquals(expectedPrefix, env["PREFIX"])
        assertEquals(expectedHome, env["HOME"])
        assertEquals(expectedTmp, env["TMPDIR"])
        assertEquals("$expectedPrefix/bin", env["PATH"])
        assertEquals("$expectedPrefix/lib", env["LD_LIBRARY_PATH"])
        assertEquals("xterm-256color", env["TERM"])
        assertEquals("en_US.UTF-8", env["LANG"])
    }

    @Test
    fun notificationGuardDirectsWorkstationTargetSdk28ToSettingsOnAndroid13To15() {
        // Android 15 (SDK 35) + workstation targetSdk 28 + user dismissed prompt -> must open Settings.
        assertEquals(
            NotificationPermissionState.DISABLED_OPEN_SETTINGS,
            WorkstationNotificationGuard.resolveState(
                sdkInt = 35,
                targetSdkVersion = 28,
                notificationsEnabled = false,
                runtimePermissionGranted = false,
            ),
        )
        // Android 15 (SDK 35) + standard targetSdk 35 + not yet granted -> can request runtime permission.
        assertEquals(
            NotificationPermissionState.REQUESTABLE_RUNTIME,
            WorkstationNotificationGuard.resolveState(
                sdkInt = 35,
                targetSdkVersion = 35,
                notificationsEnabled = false,
                runtimePermissionGranted = false,
            ),
        )
        // Enabled notifications -> ENABLED.
        assertEquals(
            NotificationPermissionState.ENABLED,
            WorkstationNotificationGuard.resolveState(
                sdkInt = 35,
                targetSdkVersion = 28,
                notificationsEnabled = true,
                runtimePermissionGranted = true,
            ),
        )
    }

    private class RecordingTerminalGateway(
        private val onExtract: (zipPath: String, targetUsrDir: String) -> BootstrapExtractSummary = { _, _ ->
            BootstrapExtractSummary(1L, 0L, 0L, 1L)
        },
    ) : TerminalEngineGateway {
        var extractCalls: Int = 0
            private set

        override fun spawnSession(config: TerminalSessionConfig): TerminalSessionHandle {
            throw UnsupportedOperationException("not used in bootstrap tests")
        }

        override fun extractBootstrapZip(zipPath: String, targetUsrDir: String): BootstrapExtractSummary {
            extractCalls += 1
            return onExtract(zipPath, targetUsrDir)
        }

        override fun activeSessionCount(): Int = 0
        override fun killAllActiveSessions(): Int = 0
        override fun close() = Unit
    }
}
