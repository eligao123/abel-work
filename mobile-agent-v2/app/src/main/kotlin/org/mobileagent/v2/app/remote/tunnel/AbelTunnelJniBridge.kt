package org.mobileagent.v2.app.remote.tunnel

import java.util.logging.Logger

/**
 * Low-level native bindings for the Abel tunnel JNI library. Every method returns a uniform JSON
 * envelope so failures are structured and never cross the JNI boundary as crashes.
 */
internal interface AbelTunnelNativeBindings {
    fun isLinked(): Boolean
    fun create(stateDir: String): String
    fun clientNodeId(handle: Long): String
    fun connect(handle: Long, endpointJson: String): String
    fun pair(handle: Long, ticketJson: String, deviceLabel: String): String
    fun call(handle: Long, requestJson: String): String
    fun cancel(handle: Long, requestId: String): String
    fun estop(handle: Long): String
    fun close(handle: Long): String
}

/**
 * Real JNI implementation backed by `libabel_tunnel_jni.so`.
 *
 * Loading prefers the `abel.tunnel.jni.path` system property (used by host JVM integration
 * harnesses) and otherwise falls back to [System.loadLibrary]. A missing or rejected library is
 * recorded as a non-sensitive status and leaves the bridge unlinked instead of crashing.
 */
internal object AbelTunnelJniBridge : AbelTunnelNativeBindings {
    private const val LIBRARY_NAME = "abel_tunnel_jni"
    private const val JNI_PATH_PROPERTY = "abel.tunnel.jni.path"
    private val LOGGER: Logger = Logger.getLogger("AbelTunnelJniBridge")

    @Volatile
    private var linked: Boolean = false

    private val status: String

    init {
        val propertyPath = try {
            System.getProperty(JNI_PATH_PROPERTY)?.trim().orEmpty()
        } catch (_: SecurityException) {
            ""
        }
        status = try {
            if (propertyPath.isNotEmpty()) {
                System.load(propertyPath)
            } else {
                System.loadLibrary(LIBRARY_NAME)
            }
            linked = true
            "linked"
        } catch (error: UnsatisfiedLinkError) {
            linked = false
            val reason = error.javaClass.simpleName
            LOGGER.warning("Abel tunnel JNI library not linked ($reason)")
            "unlinked:$reason"
        } catch (error: SecurityException) {
            linked = false
            val reason = error.javaClass.simpleName
            LOGGER.warning("Abel tunnel JNI library not linked ($reason)")
            "unlinked:$reason"
        }
    }

    internal val linkageStatus: String get() = status

    override fun isLinked(): Boolean = linked

    override fun create(stateDir: String): String = nativeCreate(stateDir)

    override fun clientNodeId(handle: Long): String = nativeClientNodeId(handle)

    override fun connect(handle: Long, endpointJson: String): String = nativeConnect(handle, endpointJson)

    override fun pair(handle: Long, ticketJson: String, deviceLabel: String): String =
        nativePair(handle, ticketJson, deviceLabel)

    override fun call(handle: Long, requestJson: String): String = nativeCall(handle, requestJson)

    override fun cancel(handle: Long, requestId: String): String = nativeCancel(handle, requestId)

    override fun estop(handle: Long): String = nativeEstop(handle)

    override fun close(handle: Long): String = nativeClose(handle)

    override fun toString(): String = "AbelTunnelJniBridge(status=$status)"

    external fun nativeCreate(stateDir: String): String

    external fun nativeClientNodeId(handle: Long): String

    external fun nativeConnect(handle: Long, endpointJson: String): String

    external fun nativePair(handle: Long, ticketJson: String, deviceLabel: String): String

    external fun nativeCall(handle: Long, requestJson: String): String

    external fun nativeCancel(handle: Long, requestId: String): String

    external fun nativeEstop(handle: Long): String

    external fun nativeClose(handle: Long): String
}
