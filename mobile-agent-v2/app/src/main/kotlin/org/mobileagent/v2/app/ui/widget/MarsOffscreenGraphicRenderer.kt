package org.mobileagent.v2.app.ui.widget

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.LruCache
import java.lang.ref.WeakReference
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.FutureTask
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.mobileagent.v2.app.chat.ChatGraphicSource
import org.mobileagent.v2.app.chat.ChatGraphicState
import org.mobileagent.v2.app.chat.GraphicFailure
import org.mobileagent.v2.app.chat.GraphicKind
import org.mobileagent.v2.app.chat.GraphicSize
import org.mobileagent.v2.app.chat.GraphicValidation
import org.mobileagent.v2.app.chat.InvalidGraphic

/** One process-wide render worker. View state and cache delivery are confined to the main thread. */
internal object MarsOffscreenGraphicRenderer {
    private const val TIMEOUT_MS = 2_000L
    private const val CACHE_BYTES = 8 * 1024 * 1024
    private const val LIVE_BYTES = 24 * 1024 * 1024
    private val handler = Handler(Looper.getMainLooper())
    private val worker = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, ArrayBlockingQueue(8)) {
        Thread(it, "Mars-Offscreen-Graphic").apply { isDaemon = true }
    }
    private data class CacheKey(val kind: GraphicKind, val ink: Int, val digest: String)

    private val cache = object : LruCache<CacheKey, Bitmap>(CACHE_BYTES) {
        override fun sizeOf(key: CacheKey, value: Bitmap): Int = value.allocationByteCount.coerceAtLeast(4_096)
    }
    // Timeline rows can outlive cache eviction. Charge retained bitmaps against a separate budget.
    private val live = mutableListOf<Pair<WeakReference<Bitmap>, Int>>()

    fun render(
        kind: GraphicKind,
        source: String,
        defaultInk: Int,
        deliver: (ChatGraphicState<Bitmap>) -> Unit,
    ): () -> Unit {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (source.length > ChatGraphicSource.MAX_SOURCE_BYTES) {
            deliver(ChatGraphicState.Failed(GraphicFailure.TOO_LARGE))
            return {}
        }
        val deadline = SystemClock.uptimeMillis() + TIMEOUT_MS
        var consumer: ((ChatGraphicState<Bitmap>) -> Unit)? = deliver
        lateinit var task: FutureTask<Unit>
        val timeout = Runnable {
            val callback = consumer
            consumer = null
            task.cancel(true)
            worker.remove(task)
            callback?.invoke(ChatGraphicState.Failed(GraphicFailure.TIMEOUT))
        }
        task = FutureTask {
            val result = try {
                val key = CacheKey(kind, defaultInk, sourceDigest(source))
                fun checkpoint() {
                    if (Thread.currentThread().isInterrupted || SystemClock.uptimeMillis() >= deadline) {
                        throw InvalidGraphic(GraphicFailure.TIMEOUT)
                    }
                }
                checkpoint()
                val cached = cache.get(key)
                if (cached != null) ChatGraphicState.Preview(cached)
                else when (val validation = ChatGraphicSource.validate(kind, source)) {
                    GraphicValidation.OrdinaryCode -> ChatGraphicState.OrdinaryCode
                    is GraphicValidation.Rejected -> ChatGraphicState.Failed(validation.reason)
                    is GraphicValidation.Accepted -> {
                        checkpoint()
                        live.removeAll { it.first.get() == null }
                        val size = validation.drawing.size
                        val bytes = (size.width * size.height * 4).coerceAtLeast(4_096)
                        if (size.width > GraphicSize.MAX_EDGE || size.height > GraphicSize.MAX_EDGE ||
                            size.width * size.height > GraphicSize.MAX_PIXELS || live.sumOf { it.second } + bytes > LIVE_BYTES
                        ) throw InvalidGraphic(GraphicFailure.BUSY)
                        val bitmap = MarsGraphicDrawing.render(validation.drawing, defaultInk, ::checkpoint)
                        live += WeakReference(bitmap) to bitmap.allocationByteCount.coerceAtLeast(4_096)
                        cache.put(key, bitmap)
                        ChatGraphicState.Preview(bitmap)
                    }
                }
            } catch (error: InvalidGraphic) {
                ChatGraphicState.Failed(error.reason)
            } catch (_: OutOfMemoryError) {
                cache.evictAll()
                ChatGraphicState.Failed(GraphicFailure.RENDER_ERROR)
            } catch (_: Exception) {
                ChatGraphicState.Failed(GraphicFailure.RENDER_ERROR)
            }
            handler.post {
                val callback = consumer
                consumer = null
                handler.removeCallbacks(timeout)
                val onTime = SystemClock.uptimeMillis() < deadline
                callback?.invoke(if (onTime) result else ChatGraphicState.Failed(GraphicFailure.TIMEOUT))
            }
        }
        handler.postAtTime(timeout, deadline)
        try {
            worker.execute(task)
        } catch (_: RejectedExecutionException) {
            handler.removeCallbacks(timeout)
            consumer = null
            deliver(ChatGraphicState.Failed(GraphicFailure.BUSY))
        }
        return {
            consumer = null
            handler.removeCallbacks(timeout)
            task.cancel(true)
            worker.remove(task)
        }
    }

    private fun sourceDigest(source: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(source.toByteArray(Charsets.UTF_8))
        return android.util.Base64.encodeToString(digest, android.util.Base64.NO_WRAP)
    }
}
