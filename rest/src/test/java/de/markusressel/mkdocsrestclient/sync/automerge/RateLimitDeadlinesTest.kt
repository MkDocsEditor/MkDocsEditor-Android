package de.markusressel.mkdocsrestclient.sync.automerge

import kotlin.test.Test
import kotlin.test.assertEquals

class RateLimitDeadlinesTest {

    @Test
    fun `a limited document waits until its deadline, others do not`() {
        val limits = RateLimitDeadlines()
        limits.limit("a", untilMs = 10_000)

        assertEquals(4_000, limits.remainingMs("a", nowMs = 6_000))
        assertEquals(0, limits.remainingMs("b", nowMs = 6_000))
        assertEquals(0, limits.remainingMs("a", nowMs = 10_000))
    }

    @Test
    fun `an earlier deadline does not shorten a later one`() {
        val limits = RateLimitDeadlines()
        limits.limit("a", untilMs = 10_000)
        limits.limit("a", untilMs = 5_000)

        assertEquals(9_000, limits.remainingMs("a", nowMs = 1_000))
    }
}
