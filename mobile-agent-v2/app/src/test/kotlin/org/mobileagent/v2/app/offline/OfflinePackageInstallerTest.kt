package org.mobileagent.v2.app.offline

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest

class OfflinePackageInstallerTest {
    @TempDir lateinit var dir: File
    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test fun `stream digest validates with bounded reads`() {
        val data = ByteArray(350_000) { (it % 239).toByte() }
        val (size, hash) = StreamingSha256.digest(ByteArrayInputStream(data), 997)
        assertEquals(data.size.toLong(), size)
        assertEquals(sha(data), hash)
    }

    @Test fun `tampered stream rejected and current package preserved`() {
        val target = File(dir, "kb_zh.db").apply { writeText("usable") }
        val valid = "expected".toByteArray()
        val manifest = OfflinePackageManifest(target.name, valid.size.toLong(), sha(valid))
        val installer = OfflinePackageInstaller(dir, bufferSize = 2)
        assertThrows(Exception::class.java) { installer.install(manifest, ByteArrayInputStream("tampered".toByteArray())) }
        assertEquals("usable", target.readText())
        assertFalse(File(dir, ".kb_zh.db.tmp").exists())
    }

    @Test fun `valid package atomically replaces old file`() {
        val target = File(dir, "rescue_poi.db").apply { writeText("old") }
        val bytes = ByteArray(90_000) { (it % 127).toByte() }
        val installed = OfflinePackageInstaller(dir, bufferSize = 1_024).install(
            OfflinePackageManifest(target.name, bytes.size.toLong(), sha(bytes)), ByteArrayInputStream(bytes),
        )
        assertEquals(target, installed)
        assertArrayEquals(bytes, target.readBytes())
        assertFalse(File(dir, ".rescue_poi.db.tmp").exists())
    }

    @Test fun `unsafe filename rejected`() {
        assertThrows(IllegalArgumentException::class.java) { OfflinePackageManifest("../outside", 0, "0".repeat(64)) }
    }
}
