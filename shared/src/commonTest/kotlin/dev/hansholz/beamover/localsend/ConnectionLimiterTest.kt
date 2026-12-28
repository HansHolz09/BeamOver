package dev.hansholz.beamover.localsend

import kotlin.test.*

class ConnectionLimiterTest {
    @Test fun limitsEachAddress() {
        val limiter = ConnectionLimiter(maxTotal = 10, maxPerAddress = 2)
        assertTrue(limiter.acquire("192.168.1.2"))
        assertTrue(limiter.acquire("::ffff:192.168.1.2"))
        assertFalse(limiter.acquire("192.168.1.2"), "both forms are one device")
        assertTrue(limiter.acquire("192.168.1.3"), "others are not affected")
        limiter.release("192.168.1.2")
        assertTrue(limiter.acquire("192.168.1.2"))
    }

    @Test fun limitsTheTotal() {
        val limiter = ConnectionLimiter(maxTotal = 2, maxPerAddress = 2)
        assertTrue(limiter.acquire("192.168.1.2"))
        assertTrue(limiter.acquire("fe80::1"))
        assertFalse(limiter.acquire("192.168.1.4"))
        limiter.release("192.168.1.2")
        assertTrue(limiter.acquire("192.168.1.4"))
    }

    @Test fun loopbackOnlyCountsTowardsTheTotal() {
        val limiter = ConnectionLimiter(maxTotal = 3, maxPerAddress = 1)
        for (address in listOf("127.0.0.1", "127.0.0.1", "::1")) assertTrue(limiter.acquire(address))
        assertFalse(limiter.acquire("127.0.0.1"))
        repeat(3) { limiter.release("127.0.0.1") }
        assertTrue(limiter.acquire("192.168.1.2"))
        assertFalse(limiter.acquire("192.168.1.2"), "releasing a loopback connection frees no slot of others")
    }
}
