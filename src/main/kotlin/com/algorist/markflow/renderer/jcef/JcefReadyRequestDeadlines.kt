package com.algorist.markflow.renderer.jcef

/** EDT-owned, monotonic dispatch-to-result deadlines. Startup phases have their own policy. */
internal class JcefReadyRequestDeadlines(
    timeoutMillis: Int,
    private val nowNanos: () -> Long = System::nanoTime,
) {
    private val timeoutNanos = timeoutMillis.toLong() * NANOS_PER_MILLI
    private val started = LinkedHashMap<String, Long>()

    init {
        require(timeoutMillis > 0)
    }

    fun start(requestId: String): Boolean {
        if (started.containsKey(requestId)) return false
        started[requestId] = nowNanos()
        return true
    }

    fun remove(requestId: String) {
        started.remove(requestId)
    }

    fun contains(requestId: String): Boolean = started.containsKey(requestId)

    fun expired(requestId: String): Boolean =
        started[requestId]?.let { remainingNanos(it, nowNanos()) == 0L } == true

    fun anyExpired(): Boolean {
        val now = nowNanos()
        return started.values.any { remainingNanos(it, now) == 0L }
    }

    /** Always round up so rearming a Swing timer cannot change the monotonic deadline. */
    fun nextDelayMillis(): Int? {
        val now = nowNanos()
        val remaining = started.values.minOfOrNull { remainingNanos(it, now) } ?: return null
        return ((remaining + NANOS_PER_MILLI - 1L) / NANOS_PER_MILLI).coerceAtLeast(1L).toInt()
    }

    fun clear() = started.clear()

    private fun remainingNanos(start: Long, now: Long): Long {
        val elapsed = (now - start).coerceAtLeast(0L)
        return (timeoutNanos - elapsed).coerceAtLeast(0L)
    }

    companion object {
        private const val NANOS_PER_MILLI = 1_000_000L
    }
}

internal enum class JcefReadyResponseDisposition {
    IGNORE,
    RETIRE_TIMEOUT,
    RETIRE_STALLED,
    COMPLETE,
}

/** A single expired dispatched request invalidates the shared renderer realm; an otherwise
 * timely response must not outrun the overdue EDT retirement timer. Only a dispatched,
 * identity-matched explicit abandoned-engine result can retire on stall. */
internal fun readyResponseDisposition(
    deadlines: JcefReadyRequestDeadlines,
    requestId: String,
    identityMatches: Boolean,
    kindMatches: Boolean,
    status: String?,
    code: String?,
): JcefReadyResponseDisposition = when {
    !deadlines.contains(requestId) -> JcefReadyResponseDisposition.IGNORE
    deadlines.anyExpired() -> JcefReadyResponseDisposition.RETIRE_TIMEOUT
    identityMatches && kindMatches && status == "failure" && code == "BACKEND_STALLED" ->
        JcefReadyResponseDisposition.RETIRE_STALLED
    else -> JcefReadyResponseDisposition.COMPLETE
}

/** Complete revoked callbacks independently; a failing consumer must not prevent realm cleanup. */
internal fun completeRendererRetirement(
    completions: List<() -> Unit>,
    onCallbackFailure: (Throwable) -> Unit,
    cleanup: () -> Unit,
) {
    try {
        completions.forEach { completion ->
            runCatching(completion).onFailure { failure -> runCatching { onCallbackFailure(failure) } }
        }
    } finally {
        cleanup()
    }
}
