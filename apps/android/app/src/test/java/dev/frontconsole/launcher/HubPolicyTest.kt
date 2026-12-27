package dev.frontconsole.launcher

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class HubPolicyTest {
    private var now = 0L
    private var sequence = 0
    private val pairing = HubPairing({ now }) { ++sequence }

    @Test fun idleHubAndClosedDialogRejectNewDevices() {
        assertFalse(pairing.consume(""))
        assertFalse(pairing.consume("000001"))
        val shown = pairing.displayed()
        assertEquals("000001", shown)
        pairing.clear()
        assertFalse(pairing.consume(shown))
        val next = pairing.displayed()
        assertNotEquals(shown, next)
        assertTrue(pairing.consume(next))
        assertFalse(pairing.consume(next))
    }

    @Test fun serverDoesNotExtendDeadlineWhileDialogRefreshes() {
        val first = pairing.displayed()
        now = 299_999
        assertEquals(first, pairing.displayed())
        now++
        assertFalse(pairing.consume(first))
        val current = pairing.displayed()
        assertNotEquals(first, current)
        assertTrue(pairing.consume(current))
    }

    @Test fun attemptLimitResetsOnlyOnNewCode() {
        val code = pairing.displayed()
        repeat(10) { assertFalse(pairing.consume("999999")) }
        assertFalse(pairing.consume(code))
        assertEquals(code, pairing.displayed())
        val replacement = pairing.displayed(renew = true)
        assertFalse(pairing.consume(code))
        assertTrue(pairing.consume(replacement))
    }

    @Test fun retryStartsImmediatelyAndBacksOffWithLimit() = runBlocking {
        val delays = mutableListOf<Long>()
        var attempts = 0
        val job = launch {
            keepHubOnline(wait = {
                delays += it
                yield()
            }) { ++attempts == 8 }
        }
        while (delays.size < 8) yield()
        job.cancelAndJoin()
        assertEquals(listOf(1000L, 2000L, 4000L, 8000L, 16000L, 30000L, 30000L, 1000L), delays.take(8))
        val stoppedAt = attempts
        yield()
        assertEquals(stoppedAt, attempts)
    }
}
