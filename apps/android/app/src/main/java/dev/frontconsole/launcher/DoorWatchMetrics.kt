package dev.frontconsole.launcher

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Main-thread trial. Keep aggregate counters only, with no history between trials. */
internal class DoorWatchMetrics(private val onBoundary: () -> Unit = {}) {
    companion object {
        const val MAX_FRAMES = 30
        const val DURATION_MS = 20_000L
    }

    data class Trial(
        val owner: Boolean,
        val startedAt: Long,
        val running: Boolean = true,
        val frames: Int = 0,
        val compared: Int = 0,
        val baselineErrors: Int = 0,
        val enhancedErrors: Int = 0,
        val totalMs: Long = 0,
        val peakMs: Long = 0,
        val timedPairs: Int = 0,
        val activeMs: Long = 0,
        val referenceMs: Long = 0
    ) {
        val meanMs get() = if (frames == 0) null else (totalMs + frames / 2) / frames
    }

    private val result = MutableStateFlow<Trial?>(null)
    val trial = result.asStateFlow()
    val running get() = result.value?.running == true
    private var lastCapture = -1L

    fun start(owner: Boolean, now: Long) {
        if (running || now < 0) return
        lastCapture = now - 1
        result.value = Trial(owner, now)
        onBoundary()
    }

    /** Use elapsedRealtime at completion and the time since camera capture. */
    fun record(baseline: Boolean?, enhanced: Boolean?, latencyMs: Long, now: Long, hasFace: Boolean = true,
               activeMs: Long? = null) {
        val current = result.value?.takeIf { it.running } ?: return
        if (now - current.startedAt >= DURATION_MS) return finish()
        if (latencyMs !in 0L..DoorWatchPresence.EXPIRES_MS || now < current.startedAt) return
        val captured = now - latencyMs
        if (captured <= lastCapture) return
        lastCapture = captured

        // Missing decisions never count as a correct rejection or a false match.
        // An empty scene cannot demonstrate successful rejection of an impostor.
        val paired = baseline != null && enhanced != null && (current.owner || hasFace)
        val count = current.frames + 1
        val measured = activeMs?.takeIf { it in 0L..latencyMs }
        result.value = current.copy(
            running = count < MAX_FRAMES,
            frames = count,
            compared = current.compared + if (paired) 1 else 0,
            baselineErrors = current.baselineErrors + if (paired && baseline != current.owner) 1 else 0,
            enhancedErrors = current.enhancedErrors + if (paired && enhanced != current.owner) 1 else 0,
            totalMs = current.totalMs + latencyMs,
            peakMs = maxOf(current.peakMs, latencyMs),
            timedPairs = current.timedPairs + if (measured == null) 0 else 1,
            activeMs = current.activeMs + (measured ?: 0),
            referenceMs = current.referenceMs + (measured?.let { latencyMs - it } ?: 0)
        )
        if (!running) onBoundary()
    }

    /** End measurement early or on the UI deadline, even if the camera stalls. */
    fun finish() {
        val current = result.value ?: return
        if (!current.running) return
        result.value = current.copy(running = false)
        onBoundary()
    }

    fun stop() {
        val wasRunning = running
        result.value = null
        lastCapture = -1L
        if (wasRunning) onBoundary()
    }
}
