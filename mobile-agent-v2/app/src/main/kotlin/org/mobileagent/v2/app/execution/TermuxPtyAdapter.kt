package org.mobileagent.v2.app.execution

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

interface PtyProcess {
    val stdout: InputStream
    val stderr: InputStream
    val stdin: java.io.OutputStream
    fun waitFor(timeout: Long, unit: TimeUnit): Boolean
    fun exitValue(): Int
    fun destroy()
    fun destroyForcibly()
    fun close()
}

fun interface PtyProcessFactory { fun start(argv: List<String>): PtyProcess }

class JvmPtyProcessFactory : PtyProcessFactory {
    override fun start(argv: List<String>): PtyProcess {
        val process = ProcessBuilder(argv).start()
        return object : PtyProcess {
            override val stdout: InputStream = process.inputStream
            override val stderr: InputStream = process.errorStream
            override val stdin: java.io.OutputStream = process.outputStream
            override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = process.waitFor(timeout, unit)
            override fun exitValue(): Int = process.exitValue()
            override fun destroy() = process.destroy()
            override fun destroyForcibly() { process.destroyForcibly() }
            override fun close() { process.inputStream.close(); process.errorStream.close(); process.outputStream.close() }
        }
    }
}

data class PtyExecution(val exitCode: Int?, val stdout: ByteArray, val timedOut: Boolean, val cancelled: Boolean, val truncated: Boolean)

class TermuxPtyAdapter(
    private val processFactory: PtyProcessFactory = JvmPtyProcessFactory(),
    approvedExecutables: Set<String>,
    private val maxStdoutBytes: Int = 1_048_576,
    private val maxStderrBytes: Int = 65_536,
) {
    private val approved: Set<String> = approvedExecutables.toSet()
    private val active: MutableMap<String, PtyProcess> = ConcurrentHashMap()
    private val stopped: MutableMap<String, AtomicBoolean> = ConcurrentHashMap()
    private val cancelRequested: MutableMap<String, AtomicBoolean> = ConcurrentHashMap()

    init { require(maxStdoutBytes > 0 && maxStderrBytes > 0) }

    fun execute(handleId: String, argv: List<String>, stdin: ByteArray = byteArrayOf(), timeoutMillis: Long, isCancelled: () -> Boolean = { false }): PtyExecution {
        require(handleId.isNotBlank() && timeoutMillis > 0)
        require(argv.isNotEmpty() && argv.first() in approved && argv.all(::isSafeArgumentToken))
        val process = try { processFactory.start(argv.toList()) } catch (_: Exception) {
            throw IllegalStateException("PTY process could not be started")
        }
        val stopOnce = AtomicBoolean(false)
        fun stop() {
            if (stopOnce.compareAndSet(false, true)) {
                runCatching { process.destroy() }
                if (runCatching { process.waitFor(200, TimeUnit.MILLISECONDS) }.getOrDefault(false).not()) runCatching { process.destroyForcibly() }
                runCatching { process.close() }
            }
        }
        active[handleId] = process
        stopped[handleId] = stopOnce
        val cancellation: AtomicBoolean = AtomicBoolean(false)
        cancelRequested[handleId] = cancellation
        val reader = Executors.newFixedThreadPool(2)
        val outFuture = reader.submit<BoundedBytes> { readBounded(process.stdout, maxStdoutBytes) }
        val errFuture = reader.submit<BoundedBytes> { readBounded(process.stderr, maxStderrBytes) }
        var timedOut = false
        var wasCancelled = false
        try {
            process.stdin.use { it.write(stdin); it.flush() }
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
            while (true) {
                if (isCancelled() || Thread.currentThread().isInterrupted) { cancellation.set(true); wasCancelled = true; stop(); break }
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0) { timedOut = true; stop(); break }
                if (process.waitFor(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(50)), TimeUnit.NANOSECONDS)) {
                    wasCancelled = cancellation.get()
                    break
                }
            }
            val out = runCatching { outFuture.get(500, TimeUnit.MILLISECONDS) }.getOrDefault(BoundedBytes(byteArrayOf(), true))
            val err = runCatching { errFuture.get(500, TimeUnit.MILLISECONDS) }.getOrDefault(BoundedBytes(byteArrayOf(), true))
            return PtyExecution(runCatching { process.exitValue() }.getOrNull(), out.bytes, timedOut, wasCancelled, out.truncated || err.truncated)
        } finally {
            active.remove(handleId, process)
            stopped.remove(handleId)
            cancelRequested.remove(handleId)
            runCatching { process.close() }
            reader.shutdownNow()
        }
    }

    fun cancel(handleId: String): Boolean {
        val process = active[handleId] ?: return false
        val once = stopped[handleId] ?: return false
        cancelRequested[handleId]?.set(true)
        if (once.compareAndSet(false, true)) {
            runCatching { process.destroy() }
            runCatching { process.destroyForcibly() }
            runCatching { process.close() }
            return true
        }
        return true
    }

    fun cancelAll() { active.keys.toList().forEach(::cancel) }

    private data class BoundedBytes(val bytes: ByteArray, val truncated: Boolean)

    private fun isSafeArgumentToken(value: String): Boolean = value.none { character ->
        character.code < 0x20 || character.code == 0x7f || character in setOf(';', '|', '&', '<', '>', '`', '$')
    } && !value.contains("$(")

    private fun readBounded(input: InputStream, limit: Int): BoundedBytes {
        val output = ByteArrayOutputStream(minOf(limit, 8192))
        val buffer = ByteArray(8192)
        var truncated = false
        input.use { stream ->
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                val accepted = minOf(count, limit - output.size())
                if (accepted > 0) output.write(buffer, 0, accepted)
                if (accepted < count) truncated = true
            }
        }
        return BoundedBytes(output.toByteArray(), truncated)
    }
}
