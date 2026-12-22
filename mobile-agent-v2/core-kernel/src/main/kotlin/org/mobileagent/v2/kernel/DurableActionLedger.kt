package org.mobileagent.v2.kernel

import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.BiometricTokenSigner
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.SignedActionToken
import org.mobileagent.v2.spi.SqliteStore
import org.mobileagent.v2.spi.TokenSignatureVerifier
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.nio.charset.StandardCharsets
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/** Durable states used by the at-most-once action ledger. */
enum class LedgerState {
    PENDING_APPROVAL,
    SIGNED_READY,
    EXECUTING,
    EXECUTED,
    ABORTED,
    EXECUTION_OUTCOME_UNKNOWN,
    RECOVERED_UNCERTAIN_HALTED,
}

data class LedgerAction(
    val sessionId: String,
    val actionId: String,
    val captureFingerprint: String,
    val actionSpecHash: String,
    val monotonicDeadlineNanos: Long,
    val state: LedgerState,
) {
    constructor(
        sessionId: String,
        actionId: String,
        captureFingerprint: String,
        monotonicDeadlineNanos: Long,
        state: LedgerState,
    ) : this(
        sessionId,
        actionId,
        captureFingerprint,
        DurableActionLedger.actionSpecHash("", ActionKind.UNKNOWN, actionId, null, null, null),
        monotonicDeadlineNanos,
        state,
    )
}

/** Canonical P-256 token signer backed only by the JDK security providers. */
class EcdsaP256TokenSigner(private val privateKey: PrivateKey) : BiometricTokenSigner {
    override fun sign(payload: ByteArray): ByteArray = Signature.getInstance("SHA256withECDSA").run {
        initSign(privateKey)
        update(payload)
        sign()
    }
}

/** Canonical P-256 token verifier backed only by the JDK security providers. */
class EcdsaP256TokenVerifier(private val publicKey: PublicKey) : TokenSignatureVerifier {
    override fun verify(payload: ByteArray, signature: ByteArray): Boolean = runCatching {
        Signature.getInstance("SHA256withECDSA").run {
            initVerify(publicKey)
            update(payload)
            verify(signature)
        }
    }.getOrDefault(false)

    companion object {
        fun generateKeyPair() = KeyPairGenerator.getInstance("EC").apply {
            initialize(ECGenParameterSpec("secp256r1"))
        }.generateKeyPair()
    }
}

/**
 * SQLite-backed at-most-once state machine. All state transitions happen inside
 * one SqliteStore transaction and every transition has a state predicate.
 */
class DurableActionLedger(
    private val store: SqliteStore,
    private val clock: Clock,
    private val signatureVerifier: TokenSignatureVerifier? = null,
) {
    init {
        initialize()
    }

    private fun initialize() {
        store.transaction {
            execute(
                """CREATE TABLE IF NOT EXISTS action_ledger (
                    action_id TEXT PRIMARY KEY,
                    session_id TEXT NOT NULL,
                    capture_fingerprint TEXT NOT NULL,
                    action_spec_hash TEXT NOT NULL DEFAULT '',
                    monotonic_deadline_nanos INTEGER NOT NULL,
                    state TEXT NOT NULL,
                    payload BLOB,
                    signature BLOB
                )""".trimIndent(),
            )
            // Keep databases created by the original V2-M0 schema readable.
            runCatching { execute("ALTER TABLE action_ledger ADD COLUMN action_spec_hash TEXT NOT NULL DEFAULT ''") }
            execute("UPDATE action_ledger SET state = 'RECOVERED_UNCERTAIN_HALTED' WHERE state = 'EXECUTING'")
        }
    }

    fun recoverUncertainExecuting(): Int = store.transaction {
        execute("UPDATE action_ledger SET state = 'RECOVERED_UNCERTAIN_HALTED' WHERE state = 'EXECUTING'")
    }

    /** Compatibility overload. New callers should provide the action content hash. */
    fun putPending(
        sessionId: String,
        actionId: String,
        captureFingerprint: String,
        monotonicDeadlineNanos: Long,
    ): Boolean = putPending(sessionId, actionId, captureFingerprint, monotonicDeadlineNanos, legacyActionSpecHash(actionId))

    fun putPending(
        sessionId: String,
        actionId: String,
        captureFingerprint: String,
        monotonicDeadlineNanos: Long,
        actionSpecHash: String,
    ): Boolean {
        if (sessionId.isBlank() || actionId.isBlank() || captureFingerprint.isBlank() || actionSpecHash.isBlank()) return false
        return store.transaction {
            execute(
                "INSERT OR IGNORE INTO action_ledger(action_id,session_id,capture_fingerprint,action_spec_hash,monotonic_deadline_nanos,state) VALUES(?,?,?,?,?,?)",
                listOf(actionId, sessionId, captureFingerprint, actionSpecHash, monotonicDeadlineNanos, LedgerState.PENDING_APPROVAL.name),
            ) == 1
        }
    }

    fun putPending(
        sessionId: String,
        actionId: String,
        captureFingerprint: String,
        actionSpecHash: String,
        monotonicDeadlineNanos: Long,
    ): Boolean = putPending(sessionId, actionId, captureFingerprint, monotonicDeadlineNanos, actionSpecHash)

    fun registerPending(
        sessionId: String,
        actionId: String,
        captureFingerprint: String,
        monotonicDeadlineNanos: Long,
    ): Boolean = putPending(sessionId, actionId, captureFingerprint, monotonicDeadlineNanos)

    fun registerPending(
        sessionId: String,
        actionId: String,
        captureFingerprint: String,
        monotonicDeadlineNanos: Long,
        actionSpecHash: String,
    ): Boolean = putPending(sessionId, actionId, captureFingerprint, monotonicDeadlineNanos, actionSpecHash)

    fun markSignedReady(actionId: String, token: SignedActionToken): Boolean {
        if (actionId.isBlank()) return false
        val parsed = parseCanonicalPayload(token.payload) ?: return false
        if (signatureVerifier?.verify(token.payload, token.signature) != true) return false
        if (parsed.actionId != actionId || parsed.monotonicDeadlineNanos <= clock.monotonicNanos()) return false
        return store.transaction {
            execute(
                """UPDATE action_ledger SET state=?,payload=?,signature=?
                   WHERE action_id=? AND session_id=? AND capture_fingerprint=? AND action_spec_hash=?
                     AND monotonic_deadline_nanos=? AND state=?""".trimIndent(),
                listOf(
                    LedgerState.SIGNED_READY.name,
                    token.payload,
                    token.signature,
                    parsed.actionId,
                    parsed.sessionId,
                    parsed.captureFingerprint,
                    parsed.actionSpecHash,
                    parsed.monotonicDeadlineNanos,
                    LedgerState.PENDING_APPROVAL.name,
                ),
            ) == 1
        }
    }

    fun markReady(actionId: String, token: SignedActionToken): Boolean = markSignedReady(actionId, token)

    /** Performs the only SIGNED_READY -> EXECUTING transition allowed for an action. */
    fun beginExecution(actionId: String, token: SignedActionToken): Boolean {
        if (actionId.isBlank()) return false
        val parsed = parseCanonicalPayload(token.payload) ?: return false
        if (signatureVerifier?.verify(token.payload, token.signature) != true) return false
        if (parsed.actionId != actionId) return false
        return store.transaction {
            val now = clock.monotonicNanos()
            execute(
                """UPDATE action_ledger SET state=?
                   WHERE action_id=? AND session_id=? AND capture_fingerprint=? AND action_spec_hash=?
                     AND state=? AND payload=? AND signature=?
                     AND monotonic_deadline_nanos = ? AND monotonic_deadline_nanos > ?""".trimIndent(),
                listOf(
                    LedgerState.EXECUTING.name,
                    actionId,
                    parsed.sessionId,
                    parsed.captureFingerprint,
                    parsed.actionSpecHash,
                    LedgerState.SIGNED_READY.name,
                    token.payload,
                    token.signature,
                    parsed.monotonicDeadlineNanos,
                    now,
                ),
            ) == 1
        }
    }

    fun claimForExecution(actionId: String, token: SignedActionToken): Boolean = beginExecution(actionId, token)

    fun markExecuted(actionId: String): Boolean = transitionFromExecuting(actionId, LedgerState.EXECUTED)

    fun markAborted(actionId: String): Boolean = transitionFromExecuting(actionId, LedgerState.ABORTED)

    /** Atomically records that the OS accepted the action but confirmation was interrupted/lost. Non-replayable. */
    fun markExecutionOutcomeUnknown(actionId: String): Boolean =
        transitionFromExecuting(actionId, LedgerState.EXECUTION_OUTCOME_UNKNOWN)

    fun abortPendingOrReady(actionId: String): Boolean {
        if (actionId.isBlank()) return false
        return store.transaction {
            execute(
                "UPDATE action_ledger SET state=? WHERE action_id=? AND state IN (?,?)",
                listOf(LedgerState.ABORTED.name, actionId, LedgerState.PENDING_APPROVAL.name, LedgerState.SIGNED_READY.name),
            ) == 1
        }
    }

    /** Cold-start recovery closes approvals that could not have been consumed safely. */
    fun recoverPendingOrReady(): Int = store.transaction {
        execute(
            "UPDATE action_ledger SET state=? WHERE state IN (?,?)",
            listOf(
                LedgerState.ABORTED.name,
                LedgerState.PENDING_APPROVAL.name,
                LedgerState.SIGNED_READY.name,
            ),
        )
    }

    private fun transitionFromExecuting(actionId: String, target: LedgerState): Boolean = store.transaction {
        execute(
            "UPDATE action_ledger SET state=? WHERE action_id=? AND state=?",
            listOf(target.name, actionId, LedgerState.EXECUTING.name),
        ) == 1
    }

    fun get(actionId: String): LedgerAction? = store.transaction {
        query(
            "SELECT session_id,action_id,capture_fingerprint,action_spec_hash,monotonic_deadline_nanos,state FROM action_ledger WHERE action_id=?",
            listOf(actionId),
        ).singleOrNull()?.let { row ->
            LedgerAction(
                sessionId = row.string("session_id"),
                actionId = row.string("action_id"),
                captureFingerprint = row.string("capture_fingerprint"),
                actionSpecHash = row.string("action_spec_hash"),
                monotonicDeadlineNanos = row.long("monotonic_deadline_nanos"),
                state = LedgerState.valueOf(row.string("state")),
            )
        }
    }

    fun stateOf(actionId: String): LedgerState? = get(actionId)?.state

    /** Supplies the original signed bytes for an offline replay check on a consumed action. */
    fun executedToken(actionId: String): SignedActionToken? = store.transaction {
        query(
            "SELECT payload, signature FROM action_ledger WHERE action_id=? AND state=?",
            listOf(actionId, LedgerState.EXECUTED.name),
        ).singleOrNull()?.let { row ->
            SignedActionToken(row["payload"] as ByteArray, row["signature"] as ByteArray)
        }
    }

    companion object {
        /** A length-prefixed specification includes all coordinates used by the actuator, including swipe endpoints. */
        fun actionSpecHash(packageName: String, proposal: ActionProposal): String {
            val fields = listOf(packageName, proposal.actionKind.name, proposal.nodeId,
                proposal.xPx?.toString(), proposal.yPx?.toString(), proposal.text,
                proposal.metadata["endXPx"], proposal.metadata["endYPx"])
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).use { data ->
                fields.forEach { field ->
                    if (field == null) data.writeInt(-1) else writeField(data, field)
                }
            }
            return payloadDigest(bytes.toByteArray()).toHex()
        }

        /** SHA-256 of normalized action content, encoded as lowercase hexadecimal. */
        fun actionSpecHash(
            packageName: String,
            actionKind: ActionKind,
            nodeId: String?,
            xPx: Int?,
            yPx: Int?,
            text: String?,
        ): String {
            val normalized = listOf(packageName, actionKind.name, nodeId ?: "<null>", xPx?.toString() ?: "<null>", yPx?.toString() ?: "<null>", text ?: "<null>")
                .joinToString("\u001F")
            return MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray(StandardCharsets.UTF_8)).toHex()
        }

        /** Length-prefixed canonical encoding binds the action content hash to the token. */
        fun canonicalPayload(
            sessionId: String,
            actionId: String,
            captureFingerprint: String,
            actionSpecHash: String,
            monotonicDeadlineNanos: Long,
        ): ByteArray {
            require(sessionId.isNotBlank() && actionId.isNotBlank() && captureFingerprint.isNotBlank() && actionSpecHash.isNotBlank())
            return ByteArrayOutputStream().use { output ->
                DataOutputStream(output).use { data ->
                    writeField(data, sessionId)
                    writeField(data, actionId)
                    writeField(data, captureFingerprint)
                    writeField(data, actionSpecHash)
                    data.writeLong(monotonicDeadlineNanos)
                }
                output.toByteArray()
            }
        }

        /** Compatibility overload for the original V2-M0 token shape. */
        fun canonicalPayload(sessionId: String, actionId: String, captureFingerprint: String, monotonicDeadlineNanos: Long): ByteArray =
            canonicalPayload(sessionId, actionId, captureFingerprint, legacyActionSpecHash(actionId), monotonicDeadlineNanos)

        fun payloadDigest(payload: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(payload)

        fun signCanonical(
            signer: BiometricTokenSigner,
            sessionId: String,
            actionId: String,
            captureFingerprint: String,
            actionSpecHash: String,
            monotonicDeadlineNanos: Long,
        ): SignedActionToken {
            val payload = canonicalPayload(sessionId, actionId, captureFingerprint, actionSpecHash, monotonicDeadlineNanos)
            return SignedActionToken(payload, signer.sign(payload))
        }

        fun canonicalPayload(
            sessionId: String,
            actionId: String,
            captureFingerprint: String,
            monotonicDeadlineNanos: Long,
            actionSpecHash: String,
        ): ByteArray = canonicalPayload(sessionId, actionId, captureFingerprint, actionSpecHash, monotonicDeadlineNanos)

        fun signCanonical(
            signer: BiometricTokenSigner,
            sessionId: String,
            actionId: String,
            captureFingerprint: String,
            monotonicDeadlineNanos: Long,
            actionSpecHash: String,
        ): SignedActionToken = signCanonical(signer, sessionId, actionId, captureFingerprint, actionSpecHash, monotonicDeadlineNanos)

        fun signCanonical(
            signer: BiometricTokenSigner,
            sessionId: String,
            actionId: String,
            captureFingerprint: String,
            monotonicDeadlineNanos: Long,
        ): SignedActionToken {
            val payload = canonicalPayload(sessionId, actionId, captureFingerprint, monotonicDeadlineNanos)
            return SignedActionToken(payload, signer.sign(payload))
        }

        private fun legacyActionSpecHash(actionId: String): String =
            MessageDigest.getInstance("SHA-256").digest("legacy:$actionId".toByteArray(StandardCharsets.UTF_8)).toHex()

        private fun ByteArray.toHex(): String = joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

        private fun writeField(data: DataOutputStream, value: String) {
            val bytes = value.toByteArray(StandardCharsets.UTF_8)
            require(bytes.size <= 1 shl 24) { "canonical field is too large" }
            data.writeInt(bytes.size)
            data.write(bytes)
        }
    }

    private data class ParsedPayload(
        val sessionId: String,
        val actionId: String,
        val captureFingerprint: String,
        val actionSpecHash: String,
        val monotonicDeadlineNanos: Long,
    )

    private fun parseCanonicalPayload(payload: ByteArray): ParsedPayload? = runCatching {
        DataInputStream(ByteArrayInputStream(payload)).use { data ->
            val result = ParsedPayload(readField(data), readField(data), readField(data), readField(data), data.readLong())
            require(result.sessionId.isNotBlank() && result.actionId.isNotBlank() && result.captureFingerprint.isNotBlank() && result.actionSpecHash.isNotBlank())
            require(data.available() == 0)
            result
        }
    }.getOrNull()

    private fun readField(data: DataInputStream): String {
        val length = data.readInt()
        require(length >= 0 && length <= data.available())
        val bytes = ByteArray(length)
        data.readFully(bytes)
        return bytes.toString(StandardCharsets.UTF_8)
    }

    private fun Map<String, Any?>.string(key: String): String = get(key)?.toString() ?: error("missing $key")

    private fun Map<String, Any?>.long(key: String): Long = when (val value = get(key)) {
        is Number -> value.toLong()
        else -> value.toString().toLong()
    }
}
