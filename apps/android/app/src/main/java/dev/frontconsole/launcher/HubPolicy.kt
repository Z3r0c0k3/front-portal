package dev.frontconsole.launcher

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

internal enum class HubStatus(val title: String) {
    STARTING("허브 준비 중"), ONLINE("허브 실행 중 · 항상 켜짐"),
    RETRYING("허브 연결 재시도 중"), RESTRICTED("Android에서 허브 실행을 제한했어요")
}

/** The attempt suspends for the lifetime of both listeners if binding succeeds. */
internal suspend fun keepHubOnline(
    wait: suspend (Long) -> Unit = { delay(it) },
    attempt: suspend () -> Boolean
) {
    var backoff = 1_000L
    while (currentCoroutineContext().isActive) {
        if (attempt()) backoff = 1_000L
        wait(backoff)
        backoff = (backoff * 2).coerceAtMost(30_000L)
    }
}

/** The hub can run unattended. New pairings require a code shown on this device. */
internal class HubPairing(private val now: () -> Long, private val next: () -> Int) {
    private var code: String? = null
    private var deadline = 0L
    private var failures = 0

    @Synchronized fun displayed(renew: Boolean = false): String {
        val time = now()
        if (renew || code == null || time >= deadline) {
            code = next().toString().padStart(6, '0')
            deadline = time + 300_000L
            failures = 0
        }
        return checkNotNull(code)
    }

    @Synchronized fun clear() { code = null }

    @Synchronized fun consume(submitted: String): Boolean {
        val expected = code ?: return false
        if (now() >= deadline || failures >= 10) return false
        if (submitted != expected) {
            failures++
            return false
        }
        code = null
        return true
    }
}
