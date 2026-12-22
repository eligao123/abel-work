package org.mobileagent.v2.app.node

import androidx.annotation.Keep

internal interface EmbeddedNodeNative {
    fun start(dataDir: String, worldModelPath: String, port: Int, token: String): Int
    fun stop(): Boolean
    fun isRunning(): Boolean
}

internal enum class EmbeddedNodeStatus { STOPPED, RUNNING, UNAVAILABLE }

@Keep
internal object EmbeddedNodeBridge : EmbeddedNodeNative {
    private val lifecycle = EmbeddedNodeLifecycle(
        load = { System.loadLibrary("mars_node_daemon") },
        startNative = ::startEmbeddedNode,
        stopNative = ::stopEmbeddedNode,
        isRunningNative = ::isEmbeddedNodeRunning,
    )

    override fun start(dataDir: String, worldModelPath: String, port: Int, token: String): Int =
        lifecycle.start(dataDir, worldModelPath, port, token)

    override fun stop(): Boolean = lifecycle.stop()

    override fun isRunning(): Boolean = lifecycle.isRunning()

    fun status(): EmbeddedNodeStatus = lifecycle.status()

    private external fun startEmbeddedNode(
        dataDir: String,
        worldModelPath: String,
        port: Int,
        token: String,
    ): Int
    private external fun stopEmbeddedNode()
    private external fun isEmbeddedNodeRunning(): Boolean
}

internal class EmbeddedNodeLifecycle(
    load: () -> Unit,
    private val startNative: (String, String, Int, String) -> Int,
    private val stopNative: () -> Unit,
    private val isRunningNative: () -> Boolean,
) : EmbeddedNodeNative {
    private class Listener(
        val dataDir: String,
        val worldModelPath: String,
        val token: String,
        val port: Int,
    )

    private val loaded by lazy {
        guard(false) {
            load()
            true
        }
    }
    private var listener: Listener? = null

    @Synchronized
    override fun start(dataDir: String, worldModelPath: String, port: Int, token: String): Int {
        when (status()) {
            EmbeddedNodeStatus.UNAVAILABLE -> return -1
            EmbeddedNodeStatus.RUNNING -> {
                val active = listener ?: return -1
                // Rust retains the running listener's configuration and credentials.
                return if (dataDir == active.dataDir && worldModelPath == active.worldModelPath &&
                    token == active.token && (port == 0 || port == active.port)
                ) {
                    active.port
                } else {
                    -1
                }
            }
            EmbeddedNodeStatus.STOPPED -> Unit
        }
        val boundPort = guard(-1) { startNative(dataDir, worldModelPath, port, token) }
        if (boundPort !in 1..65535) return -1
        listener = Listener(dataDir, worldModelPath, token, boundPort)
        return boundPort
    }

    @Synchronized
    override fun stop(): Boolean {
        val state = status()
        if (state == EmbeddedNodeStatus.UNAVAILABLE) return false
        if (state == EmbeddedNodeStatus.STOPPED && listener == null) return true
        return guard(false) {
            stopNative()
            if (isRunningNative()) return false
            listener = null
            true
        }
    }

    override fun isRunning(): Boolean = status() == EmbeddedNodeStatus.RUNNING

    @Synchronized
    fun status(): EmbeddedNodeStatus {
        if (!loaded) return EmbeddedNodeStatus.UNAVAILABLE
        return guard(EmbeddedNodeStatus.UNAVAILABLE) {
            if (isRunningNative()) EmbeddedNodeStatus.RUNNING else EmbeddedNodeStatus.STOPPED
        }
    }

    private inline fun <T> guard(unavailable: T, call: () -> T): T = try {
        call()
    } catch (_: LinkageError) {
        unavailable
    } catch (_: Exception) {
        unavailable
    }
}
