package org.mobileagent.v2.app.rag

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class NativeOrtEmbedderBridgeTest {

    private data class EmbedCall(
        val handle: Long,
        val inputIds: List<Long>,
        val attentionMask: List<Long>,
        val tokenTypeIds: List<Long>?,
        val poolingMode: Int,
    )

    private class FakeNativeApi(
        var nextHandle: Long = TEST_HANDLE,
        var embedResult: FloatArray = floatArrayOf(0.6f, 0.8f),
    ) : OrtEmbedderNativeApi {
        val createCalls = mutableListOf<Pair<String, Int>>()
        val embedCalls = mutableListOf<EmbedCall>()
        val closeCalls = mutableListOf<Long>()
        val activeEmbeds = AtomicInteger(0)
        val closeObservedWhileEmbedding = AtomicBoolean(false)

        var createFailure: RuntimeException? = null
        var embedFailure: RuntimeException? = null
        var embedHook: (() -> Unit)? = null

        override fun probeRuntime(): String = "1.28.2"

        override fun createSession(modelPath: String, intraThreads: Int): Long {
            createFailure?.let { throw it }
            createCalls += modelPath to intraThreads
            return nextHandle
        }

        override fun embed(
            handle: Long,
            inputIds: LongArray,
            attentionMask: LongArray,
            tokenTypeIds: LongArray?,
            poolingMode: Int,
        ): FloatArray {
            embedCalls += EmbedCall(
                handle = handle,
                inputIds = inputIds.toList(),
                attentionMask = attentionMask.toList(),
                tokenTypeIds = tokenTypeIds?.toList(),
                poolingMode = poolingMode,
            )
            activeEmbeds.incrementAndGet()
            try {
                embedHook?.invoke()
                embedFailure?.let { throw it }
                return embedResult.copyOf()
            } finally {
                activeEmbeds.decrementAndGet()
            }
        }

        override fun closeSession(handle: Long) {
            if (activeEmbeds.get() > 0) {
                closeObservedWhileEmbedding.set(true)
            }
            closeCalls += handle
        }
    }

    @Test
    fun sessionForwardsModelPathAndClampsIntraThreads() {
        val fake = FakeNativeApi()
        val session = NativeOrtEmbedderSession(fake, MODEL_PATH, 9)

        assertEquals(listOf(MODEL_PATH to 4), fake.createCalls)
        session.close()
        assertEquals(listOf(TEST_HANDLE), fake.closeCalls)
    }

    @Test
    fun sessionUsesDefaultTwoThreadsWhenNotSpecified() {
        val fake = FakeNativeApi()
        val session = NativeOrtEmbedderSession(fake, MODEL_PATH)

        assertEquals(listOf(MODEL_PATH to NativeOrtEmbedderSession.DEFAULT_INTRA_THREADS), fake.createCalls)
        assertEquals(2, NativeOrtEmbedderSession.DEFAULT_INTRA_THREADS)
        session.close()
        assertEquals(listOf(TEST_HANDLE), fake.closeCalls)
    }

    @Test
    fun clampIntraThreadsCoversNegativeZeroInRangeAndOverflow() {
        val expectations = listOf(
            Int.MIN_VALUE to 2,
            -5 to 2,
            -1 to 2,
            0 to 2,
            1 to 1,
            2 to 2,
            4 to 4,
            5 to 4,
            Int.MAX_VALUE to 4,
        )
        for ((input, expected) in expectations) {
            assertEquals(expected, NativeOrtEmbedderSession.clampIntraThreads(input), "input=$input")
            val fake = FakeNativeApi()
            val session = NativeOrtEmbedderSession(fake, MODEL_PATH, input)
            assertEquals(expected, fake.createCalls.single().second, "input=$input")
            session.close()
        }
    }

    @Test
    fun embedForwardsClsAndMeanRequests() {
        val fake = FakeNativeApi(embedResult = floatArrayOf(0.6f, 0.8f))
        val session = NativeOrtEmbedderSession(fake, MODEL_PATH)
        val ids = longArrayOf(101L, 234L, 102L)
        val mask = longArrayOf(1L, 1L, 1L)

        val first = session.embed(ids, mask)
        assertArrayEquals(floatArrayOf(0.6f, 0.8f), first, 0f)

        val tokenTypes = longArrayOf(0L, 0L, 1L)
        val second = session.embed(
            inputIds = ids,
            attentionMask = mask,
            tokenTypeIds = tokenTypes,
            poolingMode = NativeOrtEmbedderSession.POOLING_MEAN,
        )
        assertArrayEquals(floatArrayOf(0.6f, 0.8f), second, 0f)

        assertEquals(2, fake.embedCalls.size)
        val firstCall = fake.embedCalls[0]
        assertEquals(TEST_HANDLE, firstCall.handle)
        assertEquals(ids.toList(), firstCall.inputIds)
        assertEquals(mask.toList(), firstCall.attentionMask)
        assertNull(firstCall.tokenTypeIds)
        assertEquals(NativeOrtEmbedderSession.POOLING_CLS, firstCall.poolingMode)

        val secondCall = fake.embedCalls[1]
        assertEquals(TEST_HANDLE, secondCall.handle)
        assertEquals(ids.toList(), secondCall.inputIds)
        assertEquals(mask.toList(), secondCall.attentionMask)
        assertEquals(tokenTypes.toList(), secondCall.tokenTypeIds)
        assertEquals(NativeOrtEmbedderSession.POOLING_MEAN, secondCall.poolingMode)

        session.close()
        assertEquals(listOf(TEST_HANDLE), fake.closeCalls)
    }

    @Test
    fun closeIsIdempotentAndOnlyCallsNativeOnce() {
        val fake = FakeNativeApi()
        val session = NativeOrtEmbedderSession(fake, MODEL_PATH)

        assertFalse(session.isClosed)
        session.close()
        session.close()
        session.close()

        assertTrue(session.isClosed)
        assertEquals(listOf(TEST_HANDLE), fake.closeCalls)
        assertEquals(1, fake.createCalls.size)
    }

    @Test
    fun embedAfterCloseThrowsIllegalStateWithoutNativeCall() {
        val fake = FakeNativeApi()
        val session = NativeOrtEmbedderSession(fake, MODEL_PATH)
        session.close()

        assertThrows(IllegalStateException::class.java) {
            session.embed(longArrayOf(1L), longArrayOf(1L))
        }
        assertTrue(fake.embedCalls.isEmpty())
        assertEquals(listOf(TEST_HANDLE), fake.closeCalls)
    }

    @Test
    fun embedValidatesInputsBeforeTouchingNativeCode() {
        val fake = FakeNativeApi()
        val session = NativeOrtEmbedderSession(fake, MODEL_PATH)

        assertThrows(IllegalArgumentException::class.java) {
            session.embed(longArrayOf(), longArrayOf())
        }
        assertThrows(IllegalArgumentException::class.java) {
            session.embed(longArrayOf(1L, 2L), longArrayOf(1L))
        }
        assertThrows(IllegalArgumentException::class.java) {
            session.embed(longArrayOf(1L, 2L), longArrayOf(1L, 1L), longArrayOf(0L))
        }
        assertThrows(IllegalArgumentException::class.java) {
            session.embed(LongArray(NativeOrtEmbedderSession.MAX_SEQ_LEN + 1) { 1L }, LongArray(NativeOrtEmbedderSession.MAX_SEQ_LEN + 1) { 1L })
        }
        assertThrows(IllegalArgumentException::class.java) {
            session.embed(longArrayOf(1L), longArrayOf(1L), null, NativeOrtEmbedderSession.POOLING_MEAN + 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            session.embed(longArrayOf(1L), longArrayOf(1L), null, -1)
        }
        assertTrue(fake.embedCalls.isEmpty())

        val maxIds = LongArray(NativeOrtEmbedderSession.MAX_SEQ_LEN) { index -> index.toLong() }
        val maxMask = LongArray(NativeOrtEmbedderSession.MAX_SEQ_LEN) { 1L }
        val result = session.embed(maxIds, maxMask)
        assertEquals(1, fake.embedCalls.size)
        assertEquals(NativeOrtEmbedderSession.MAX_SEQ_LEN, fake.embedCalls.single().inputIds.size)
        assertArrayEquals(fake.embedResult, result, 0f)

        session.close()
        assertEquals(listOf(TEST_HANDLE), fake.closeCalls)
    }

    @Test
    fun embedRejectsEmptyTooLargeAndNonFiniteNativeOutputs() {
        val fake = FakeNativeApi()
        val session = NativeOrtEmbedderSession(fake, MODEL_PATH)
        val ids = longArrayOf(1L)
        val mask = longArrayOf(1L)

        fake.embedResult = FloatArray(0)
        assertThrows(IllegalStateException::class.java) { session.embed(ids, mask) }

        fake.embedResult = floatArrayOf(1f, Float.NaN)
        assertThrows(IllegalStateException::class.java) { session.embed(ids, mask) }

        fake.embedResult = floatArrayOf(1f, Float.POSITIVE_INFINITY)
        assertThrows(IllegalStateException::class.java) { session.embed(ids, mask) }

        fake.embedResult = FloatArray(NativeOrtEmbedderSession.MAX_EMBEDDING_DIM + 1) { 1f }
        assertThrows(IllegalStateException::class.java) { session.embed(ids, mask) }

        fake.embedResult = floatArrayOf(0.6f, 0.8f)
        assertArrayEquals(floatArrayOf(0.6f, 0.8f), session.embed(ids, mask), 0f)

        session.close()
        assertEquals(listOf(TEST_HANDLE), fake.closeCalls)
    }

    @Test
    fun constructorRejectsInvalidModelPathAndPropagatesNativeFailure() {
        val blankFake = FakeNativeApi()
        assertThrows(IllegalArgumentException::class.java) {
            NativeOrtEmbedderSession(blankFake, "   ")
        }
        assertTrue(blankFake.createCalls.isEmpty())
        assertTrue(blankFake.closeCalls.isEmpty())

        val zeroHandleFake = FakeNativeApi(nextHandle = 0L)
        assertThrows(IllegalStateException::class.java) {
            NativeOrtEmbedderSession(zeroHandleFake, MODEL_PATH)
        }
        assertTrue(zeroHandleFake.closeCalls.isEmpty())

        val failingFake = FakeNativeApi().apply {
            createFailure = IllegalStateException("model load failed")
        }
        val error = assertThrows(IllegalStateException::class.java) {
            NativeOrtEmbedderSession(failingFake, MODEL_PATH)
        }
        assertEquals("model load failed", error.message)
        assertTrue(failingFake.closeCalls.isEmpty())
    }

    @Test
    fun concurrentEmbedAndCloseDoNotOverlapAndCloseWaitsForEmbed() {
        val fake = FakeNativeApi(embedResult = floatArrayOf(0.6f, 0.8f))
        val embedEntered = CountDownLatch(1)
        val releaseEmbed = CountDownLatch(1)
        fake.embedHook = {
            embedEntered.countDown()
            if (!releaseEmbed.await(5, TimeUnit.SECONDS)) {
                throw IllegalStateException("timed out waiting to release embed")
            }
        }
        val session = NativeOrtEmbedderSession(fake, MODEL_PATH)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val embedFuture = executor.submit<FloatArray> {
                session.embed(longArrayOf(1L, 2L), longArrayOf(1L, 1L))
            }
            assertTrue(embedEntered.await(5, TimeUnit.SECONDS))

            val closeStarted = CountDownLatch(1)
            val closeFuture = executor.submit {
                closeStarted.countDown()
                session.close()
            }
            assertTrue(closeStarted.await(5, TimeUnit.SECONDS))
            Thread.sleep(150L)

            assertFalse(closeFuture.isDone)
            assertTrue(fake.closeCalls.isEmpty())
            assertFalse(session.isClosed)

            releaseEmbed.countDown()
            val result = embedFuture.get(5, TimeUnit.SECONDS)
            assertArrayEquals(floatArrayOf(0.6f, 0.8f), result, 0f)
            closeFuture.get(5, TimeUnit.SECONDS)

            assertTrue(session.isClosed)
            assertFalse(fake.closeObservedWhileEmbedding.get())
            assertEquals(listOf(TEST_HANDLE), fake.closeCalls)

            val embedCallCount = fake.embedCalls.size
            assertThrows(IllegalStateException::class.java) {
                session.embed(longArrayOf(1L), longArrayOf(1L))
            }
            assertEquals(embedCallCount, fake.embedCalls.size)
        } finally {
            releaseEmbed.countDown()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }

    companion object {
        private const val TEST_HANDLE = 4242L
        private const val MODEL_PATH = "/data/user/0/org.mobileagent.v2.app/files/models/bge-small-zh-v1.5/model.onnx"
    }
}
