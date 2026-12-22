package org.mobileagent.v2.app.acp

import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import java.io.InputStream
import java.io.InterruptedIOException
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/** Owns a single bridge session and its in-flight turn for one local conversation. */
internal class AgyAcpBridgeClient(
    private val settings: AgyAcpBridgeSettings,
    private val bus: EmergencyStopBus,
    private val worker: Executor,
    private val cleanup: Executor,
    private val transport: AgyAcpTransport = AgyAcpHttpsTransport(settings),
) {
    private val lock = Any()
    private var closed = false
    private var remoteSession: String? = null
    private var active: Turn? = null

    private class Turn(val generation: Any) {
        val abort = AgyAcpAbort()
        var stopped = false // guarded by the client lock
    }

    fun submit(
        text: String,
        beforePrompt: () -> Unit = {},
        onText: (String) -> Unit,
        onFinished: (AgyAcpTurnResult) -> Unit,
    ): Boolean = synchronized(lock) {
        val generation = bus.dispatchGeneration() ?: return false
        if (closed || active != null || !settings.enabled) return false
        val turn = Turn(generation)
        active = turn
        val hook: (EmergencyStopSource) -> Unit = { stop(turn) }
        val generationListener: () -> Unit = {
            if (bus.dispatchGeneration() !== generation) stop(turn)
        }
        bus.addKillHook(hook)
        bus.addListener(generationListener)
        try {
            worker.execute {
                val result = try {
                    finish(turn, executeTurn(turn, text, beforePrompt, onText))
                } finally {
                    bus.removeKillHook(hook)
                    bus.removeListener(generationListener)
                }
                onFinished(result)
            }
        } catch (_: RejectedExecutionException) {
            bus.removeKillHook(hook)
            bus.removeListener(generationListener)
            active = null
            return false
        }
        true
    }

    fun release() {
        val (turn, idleSession) = synchronized(lock) {
            closed = true
            active to if (active == null) detachSession() else null
        }
        if (turn != null) stop(turn)
        idleSession?.let { dispose(it, cancel = false) }
    }

    fun stopCurrentTurn(): Boolean {
        val turn = synchronized(lock) { active } ?: return false
        return stop(turn)
    }

    private fun stop(turn: Turn): Boolean {
        val session = synchronized(lock) {
            if (active !== turn || turn.stopped) return false
            turn.stopped = true
            detachSession()
        }
        turn.abort.abort()
        session?.let { dispose(it, cancel = true) }
        return true
    }

    private fun finish(turn: Turn, result: AgyAcpTurnResult): AgyAcpTurnResult {
        val (committed, disposable) = synchronized(lock) {
            val final = if (turn.stopped || closed || bus.dispatchGeneration() !== turn.generation) {
                AgyAcpTurnResult.Stopped
            } else result
            active = null
            final to if (final !is AgyAcpTurnResult.Done) detachSession() else null
        }
        disposable?.let { dispose(it, cancel = true) }
        return committed
    }

    private fun executeTurn(
        turn: Turn,
        text: String,
        beforePrompt: () -> Unit,
        onText: (String) -> Unit,
    ): AgyAcpTurnResult = try {
        prompt(turn, text, beforePrompt, onText)
    } catch (failure: AgyAcpException) {
        AgyAcpTurnResult.Failed(failure.failure)
    } catch (_: Exception) {
        AgyAcpTurnResult.Failed(AgyAcpFailure.CONNECTION)
    }

    private fun prompt(
        turn: Turn,
        text: String,
        beforePrompt: () -> Unit,
        onText: (String) -> Unit,
    ): AgyAcpTurnResult.Done {
        val started = System.nanoTime()
        val checkActive = {
            synchronized(lock) {
                if (closed || turn.stopped || bus.dispatchGeneration() !== turn.generation) throw InterruptedIOException()
            }
            if (Thread.currentThread().isInterrupted || System.nanoTime() - started > TimeUnit.MINUTES.toNanos(10)) {
                throw InterruptedIOException()
            }
        }
        checkActive()
        beforePrompt()
        val redactor = AgyAcpTextRedactor(settings.token, onText)
        val body = AgyAcpBridgeProtocol.promptBody(text)
        for (attempt in 0..1) {
            checkActive()
            val sid = sessionId(turn)
            checkActive()
            if (settings.model.isNotBlank()) {
                val configured = transport.request("POST", "/acp/sessions/$sid/config", AgyAcpBridgeProtocol.modelConfigBody(settings.model)) { status, _, _ ->
                    if (status == 404 && attempt == 0) false
                    else {
                        if (status !in 200..299) throw AgyAcpException(
                            if (status == 401 || status == 403) AgyAcpFailure.AUTH else AgyAcpFailure.MODEL_CONFIG,
                        )
                        true
                    }
                }
                if (!configured) {
                    synchronized(lock) { if (remoteSession == sid) detachSession() }
                    continue
                }
            }
            checkActive()
            var expired = false
            val usage = transport.request("POST", "/acp/sessions/$sid/prompt", body, turn.abort) { status, type, input ->
                if (status == 404 && attempt == 0) {
                    expired = true
                    null
                } else {
                    requireSuccess(status)
                    if (!type?.substringBefore(';').orEmpty().trim().equals("text/event-stream", true)) {
                        throw AgyAcpException(AgyAcpFailure.PROTOCOL)
                    }
                    AgyAcpBridgeProtocol.readStream(input(), checkActive, redactor::accept)
                }
            }
            checkActive()
            if (!expired) {
                redactor.finish()
                return AgyAcpTurnResult.Done(usage)
            }
            synchronized(lock) { if (remoteSession == sid) detachSession() }
        }
        throw AgyAcpException(AgyAcpFailure.PROTOCOL)
    }

    private fun sessionId(turn: Turn): String {
        synchronized(lock) { remoteSession?.let { return it } }
        // Let this short request return its ID so a concurrent stop can delete the newly created session.
        val created = transport.request("POST", "/acp/sessions", AgyAcpBridgeProtocol.createSessionBody()) { status, _, input ->
            requireSuccess(status)
            AgyAcpBridgeProtocol.sessionId(readObject(input())).takeUnless { it.contains(settings.token) }
                ?: throw AgyAcpException(AgyAcpFailure.PROTOCOL)
        }
        val retained = synchronized(lock) {
            if (closed || turn.stopped || bus.dispatchGeneration() !== turn.generation) false
            else {
                remoteSession = created
                true
            }
        }
        if (retained) return created
        dispose(created, cancel = false)
        throw InterruptedIOException()
    }

    private fun detachSession(): String? = remoteSession.also { remoteSession = null }

    private fun dispose(sid: String, cancel: Boolean) {
        // Independent executor: cancel and delete can run even if a prompt is stuck reading.
        runCatching {
            cleanup.execute {
                val path = "/acp/sessions/$sid"
                if (cancel) runCatching { transport.request("POST", "$path/cancel") { _, _, _ -> } }
                runCatching { transport.request("DELETE", path) { _, _, _ -> } }
            }
        }
    }

    companion object {
        fun health(settings: AgyAcpBridgeSettings, transport: AgyAcpTransport = AgyAcpHttpsTransport(settings)): AgyAcpHealth = try {
            transport.request("GET", "/health") { status, _, input ->
                requireSuccess(status)
                val body = readObject(input())
                if (body["ok"] == false || body["healthy"] == false) throw AgyAcpException(AgyAcpFailure.REMOTE)
                val directories = (body["allowedCwds"] ?: body["allowedDirectories"]) as? List<*>
                AgyAcpHealth.Connected(directories.orEmpty().filterIsInstance<String>().take(8).map {
                    it.replace(settings.token, "[已隐藏]").filterNot(Char::isISOControl).take(160)
                })
            }
        } catch (failure: AgyAcpException) {
            AgyAcpHealth.Failed(failure.failure)
        } catch (_: Exception) {
            AgyAcpHealth.Failed(AgyAcpFailure.CONNECTION)
        }

        private fun requireSuccess(status: Int) {
            if (status !in 200..299) throw AgyAcpException(
                if (status == 401 || status == 403) AgyAcpFailure.AUTH else AgyAcpFailure.HTTP,
            )
        }

        private fun readObject(input: InputStream): Map<String, Any?> {
            val reader = input.reader(Charsets.UTF_8)
            val result = StringBuilder()
            val buffer = CharArray(2048)
            while (true) {
                val count = reader.read(buffer)
                if (count < 0) return AgyAcpBridgeProtocol.parseObject(result.toString())
                if (result.length + count > 64 * 1024) throw AgyAcpException(AgyAcpFailure.PROTOCOL)
                result.append(buffer, 0, count)
            }
        }
    }
}

/** Keeps a possible split credential out of the timeline until its following bytes are known. */
private class AgyAcpTextRedactor(private val token: String, private val emit: (String) -> Unit) {
    private var pending = ""

    fun accept(text: String) {
        val joined = pending + text
        val safe = StringBuilder()
        var start = 0
        var match = joined.indexOf(token)
        while (match >= 0) {
            safe.append(joined, start, match).append("[已隐藏]")
            start = match + token.length
            match = joined.indexOf(token, start)
        }
        var keep = minOf(token.length - 1, joined.length - start)
        while (keep > 0 && !joined.regionMatches(joined.length - keep, token, 0, keep)) keep--
        safe.append(joined, start, joined.length - keep)
        pending = joined.takeLast(keep)
        if (safe.isNotEmpty()) emit(safe.toString())
    }

    fun finish() {
        if (pending.isNotEmpty()) emit(pending)
    }
}
