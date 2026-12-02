package com.streaming.flir.e8.session

import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

fun interface MonotonicClock {
    fun elapsedRealtimeNanos(): Long
}

object SystemMonotonicClock : MonotonicClock {
    override fun elapsedRealtimeNanos(): Long = System.nanoTime()
}

data class SessionToken(
    val id: String,
    val generation: Long,
    val startedAtNanos: Long
)

class OwnedFrameBuffer(
    val sessionId: String,
    private val data: ByteArray
) {
    @Volatile
    private var invalidated: Boolean = false

    val isValid: Boolean
        get() = !invalidated

    fun readBytesOrNull(): ByteArray? =
        if (invalidated) null else data.copyOf()

    fun invalidate() {
        invalidated = true
    }
}

class E8SessionManager(
    private val clock: MonotonicClock = SystemMonotonicClock
) {
    private val generationCounter = AtomicLong(0L)
    private val currentSessionRef = AtomicReference<SessionToken?>(null)

    val currentSession: SessionToken?
        get() = currentSessionRef.get()

    fun startNewSession(): SessionToken {
        val generation = generationCounter.incrementAndGet()
        val token = SessionToken(
            id = "e8-$generation-${UUID.randomUUID().toString().take(8)}",
            generation = generation,
            startedAtNanos = clock.elapsedRealtimeNanos()
        )
        currentSessionRef.set(token)
        return token
    }

    fun endSession(expectedSessionId: String? = null): SessionToken? {
        val current = currentSessionRef.get() ?: return null
        if (expectedSessionId != null && current.id != expectedSessionId) {
            return null
        }
        currentSessionRef.compareAndSet(current, null)
        return current
    }

    fun isSessionActive(sessionId: String): Boolean =
        currentSessionRef.get()?.id == sessionId

    fun elapsedMs(session: SessionToken?): Long {
        val now = clock.elapsedRealtimeNanos()
        val start = session?.startedAtNanos ?: return 0L
        return ((now - start).coerceAtLeast(0L)) / 1_000_000L
    }

    fun nowNanos(): Long = clock.elapsedRealtimeNanos()
}
