package org.mobileagent.v2.app.execution

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class TrustedHostConfigStoreTest {
    @Test
    fun missingConfigDefaultsToUnconfiguredAndDeniesAllHosts() {
        val storage = InMemoryHostStorage()
        val crypto = JvmAesGcmHostCrypto()
        val store = TrustedHostConfigStore(storage, crypto)

        val snapshot = store.loadSnapshot()
        assertEquals(TrustedHostStoreStatus.UNCONFIGURED, snapshot.status)
        assertTrue(snapshot.hosts.isEmpty())
        assertTrue(store.currentHosts().isEmpty())
        assertTrue(store.currentEntries().isEmpty())
        assertFalse(crypto.keyCreated)
    }

    @Test
    fun encryptedRoundTripRestoresReadySnapshotAndEnforcesAllowedTemplates() {
        val storage = InMemoryHostStorage()
        val crypto = JvmAesGcmHostCrypto()
        val first = TrustedHostConfigStore(storage, crypto)

        val entry = sampleEntry(hostId = "build-box", allowedTemplates = setOf("GRADLE_BUILD"))
        assertTrue(first.upsertHost(entry))

        val reloaded = TrustedHostConfigStore(storage, crypto)
        val snapshot = reloaded.loadSnapshot()
        assertEquals(TrustedHostStoreStatus.READY, snapshot.status)
        assertEquals(1, snapshot.hosts.size)
        assertEquals(setOf("GRADLE_BUILD"), snapshot.entries["build-box"]?.allowedTemplateIds)

        val policy = ExecutionPolicy(
            hosts = emptyMap(),
            templates = mapOf(
                "GRADLE_BUILD" to TaskTemplate("GRADLE_BUILD", TaskTemplateKind.GRADLE_BUILD, "/usr/bin/bash", setOf(":app:test"), 1800L),
                "SCRIPT_JOB" to TaskTemplate("SCRIPT_JOB", TaskTemplateKind.SCRIPT_JOB, "/usr/bin/python3", setOf("tools/verify.py"), 600L),
            ),
            pathInspector = WorkspacePathInspector { root, rel -> "$root/$rel" },
            hostsProvider = { reloaded.currentHosts() },
            allowedTemplatesForHostProvider = { hostId -> reloaded.currentEntries()[hostId]?.allowedTemplateIds },
        )
        val host = reloaded.currentHosts().getValue("build-box")
        val allowedIntent = ExecutionIntent(
            jobId = "job-allowed",
            principalId = "p-1",
            idempotencyKey = "idem-1",
            requestDigest = "digest-1",
            surface = ExecutionSurface.REMOTE_HOST,
            hostId = host.hostId,
            configVersion = host.configVersion,
            endpoint = host.endpoint,
            port = host.port,
            workspaceId = "repo",
            relativeWorkingDirectory = "mobile-agent-v2",
            templateId = "GRADLE_BUILD",
            arguments = listOf(":app:test"),
            timeoutSeconds = 60L,
            createdAt = java.time.Instant.EPOCH,
        )
        assertTrue(policy.validate(allowedIntent) is PolicyDecision.Accepted)

        val deniedIntent = allowedIntent.copy(jobId = "job-denied", idempotencyKey = "idem-2", templateId = "SCRIPT_JOB", arguments = listOf("tools/verify.py"))
        val rejected = policy.validate(deniedIntent) as PolicyDecision.Rejected
        assertEquals("TEMPLATE_NOT_ALLOWED_FOR_HOST", rejected.code)
    }

    @Test
    fun tamperedCiphertextAadTruncationWrongKeyMissingKeyAndUnknownSchemaFailClosed() {
        val storage = InMemoryHostStorage()
        val crypto = JvmAesGcmHostCrypto()
        val writer = TrustedHostConfigStore(storage, crypto)
        assertTrue(writer.upsertHost(sampleEntry()))
        val validSealed = requireNotNull(storage.read())

        // Tampered ciphertext
        val tampered = validSealed.copyOf()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0xFF).toByte()
        assertUnavailable(InMemoryHostStorage(tampered), crypto)

        // Truncated payload
        assertUnavailable(InMemoryHostStorage(validSealed.copyOf(16)), crypto)

        // AAD mismatch
        assertUnavailable(InMemoryHostStorage(validSealed), JvmAesGcmHostCrypto(existingKeys = crypto.snapshotKeys(), aadSuffix = ":tampered"))

        // Wrong key
        assertUnavailable(InMemoryHostStorage(validSealed), JvmAesGcmHostCrypto())

        // Missing key on read must NOT auto-create a key
        val missingKeyCrypto = JvmAesGcmHostCrypto()
        assertUnavailable(InMemoryHostStorage(validSealed), missingKeyCrypto)
        assertFalse(missingKeyCrypto.keyCreated)

        // Unknown schema version (mutate schemaVersion integer in valid plaintext before sealing)
        val badSchemaPayload = writer.encodePayload(emptyMap(), 1L).also {
            java.nio.ByteBuffer.wrap(it).putInt(4, TrustedHostConfigStore.SCHEMA_VERSION + 1)
        }
        val badSchemaSealed = crypto.encrypt(TrustedHostConfigStore.KEY_ALIAS, badSchemaPayload, "mars:execution-trusted-hosts:schema=1".toByteArray(StandardCharsets.US_ASCII))
        assertUnavailable(InMemoryHostStorage(badSchemaSealed), crypto)
    }

    @Test
    fun mutationsIncrementConfigVersionPreserveOldOnWriteFailureAndNotifyListeners() {
        val storage = InMemoryHostStorage()
        val crypto = JvmAesGcmHostCrypto()
        val changes = AtomicInteger(0)
        val store = TrustedHostConfigStore(storage, crypto) { changes.incrementAndGet() }
        val extraListenerCalls = AtomicInteger(0)
        val unsubscribe = store.observeChanges { extraListenerCalls.incrementAndGet() }

        assertTrue(store.upsertHost(sampleEntry(hostId = "h1", configVersion = 1L)))
        val v1 = store.currentHosts().getValue("h1").configVersion
        assertTrue(store.upsertHost(sampleEntry(hostId = "h1", configVersion = 1L)))
        val v2 = store.currentHosts().getValue("h1").configVersion
        assertTrue(v2 > v1)
        assertEquals(2, changes.get())
        assertEquals(2, extraListenerCalls.get())

        // Atomic write failure preserves previous READY state
        storage.failWrites = true
        assertFalse(store.upsertHost(sampleEntry(hostId = "h2", configVersion = 1L)))
        assertEquals(setOf("h1"), store.currentHosts().keys)
        assertEquals(v2, store.currentHosts().getValue("h1").configVersion)
        storage.failWrites = false

        // replaceAll & removeHost & clear
        assertTrue(store.replaceAll(listOf(sampleEntry(hostId = "h1", configVersion = 1L), sampleEntry(hostId = "h2", configVersion = 1L))))
        assertTrue(store.currentHosts().getValue("h1").configVersion > v2)
        assertTrue(store.removeHost("h2"))
        assertEquals(setOf("h1"), store.currentHosts().keys)

        unsubscribe()
        assertTrue(store.clear())
        assertEquals(TrustedHostStoreStatus.UNCONFIGURED, store.loadSnapshot().status)
        assertTrue(store.currentHosts().isEmpty())
    }

    @Test
    fun snapshotsAndErrorsDoNotLeakSecretsAccountOrKeyPaths() {
        val storage = InMemoryHostStorage()
        val crypto = JvmAesGcmHostCrypto()
        val store = TrustedHostConfigStore(storage, crypto)
        val entry = sampleEntry(
            hostId = "host-secret-check",
            account = "secret-ssh-user",
            sshKeyPath = "/data/data/com.termux/files/home/.ssh/id_ed25519_private",
            hostKeyPin = "SHA256:pin-secret-fingerprint",
        )
        assertTrue(store.upsertHost(entry))
        val snapshotText = store.loadSnapshot().toString()
        val entryText = store.currentEntries().getValue("host-secret-check").toString()
        for (rendered in listOf(snapshotText, entryText)) {
            assertFalse(rendered.contains("secret-ssh-user"))
            assertFalse(rendered.contains("id_ed25519_private"))
            assertFalse(rendered.contains("pin-secret-fingerprint"))
        }
    }

    private fun assertUnavailable(storage: TrustedHostStorage, crypto: TrustedHostCrypto) {
        val store = TrustedHostConfigStore(storage, crypto)
        val snapshot = store.loadSnapshot()
        assertEquals(TrustedHostStoreStatus.UNAVAILABLE, snapshot.status)
        assertTrue(snapshot.hosts.isEmpty())
        assertTrue(store.currentHosts().isEmpty())
    }

    private fun sampleEntry(
        hostId: String = "build-1",
        configVersion: Long = 1L,
        account: String = "worker-acct",
        sshKeyPath: String = "/data/ssh/id_ed25519",
        hostKeyPin: String = "SHA256:abcdef",
        allowedTemplates: Set<String> = setOf("GRADLE_BUILD", "SCRIPT_JOB"),
    ): TrustedHostEntry = TrustedHostEntry(
        host = ApprovedHostConfig(
            hostId = hostId,
            endpoint = "192.0.2.10",
            port = 2222,
            account = account,
            hostKeyPin = hostKeyPin,
            workspaces = listOf(WorkspaceRoot("repo", "/srv/mars/repo")),
            configVersion = configVersion,
            maxTimeoutSeconds = 1800L,
            sshKeyPath = sshKeyPath,
        ),
        allowedTemplateIds = allowedTemplates,
    )

    private class InMemoryHostStorage(initial: ByteArray? = null) : TrustedHostStorage {
        private var data: ByteArray? = initial?.copyOf()
        var failWrites: Boolean = false

        override fun read(): ByteArray? = data?.copyOf()

        override fun write(bytes: ByteArray) {
            if (failWrites) throw java.io.IOException("simulated disk failure")
            data = bytes.copyOf()
        }

        override fun delete() {
            data = null
        }
    }

    private class JvmAesGcmHostCrypto(
        existingKeys: Map<String, SecretKey> = emptyMap(),
        private val aadSuffix: String = "",
    ) : TrustedHostCrypto {
        private val keys = existingKeys.toMutableMap()
        private val random = SecureRandom()
        var keyCreated: Boolean = false
            private set

        fun snapshotKeys(): Map<String, SecretKey> = keys.toMap()

        override fun encrypt(alias: String, plaintext: ByteArray, aad: ByteArray): ByteArray {
            val key = keys.getOrPut(alias) {
                keyCreated = true
                KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            }
            val iv = ByteArray(12).also(random::nextBytes)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.updateAAD(aad + aadSuffix.toByteArray(StandardCharsets.US_ASCII))
            return iv + cipher.doFinal(plaintext)
        }

        override fun decrypt(alias: String, ciphertext: ByteArray, aad: ByteArray): ByteArray {
            val key = keys[alias] ?: throw IllegalStateException("missing key")
            val iv = ciphertext.copyOfRange(0, 12)
            val body = ciphertext.copyOfRange(12, ciphertext.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.updateAAD(aad + aadSuffix.toByteArray(StandardCharsets.US_ASCII))
            return cipher.doFinal(body)
        }

        override fun deleteKey(alias: String) {
            keys.remove(alias)
        }
    }
}
