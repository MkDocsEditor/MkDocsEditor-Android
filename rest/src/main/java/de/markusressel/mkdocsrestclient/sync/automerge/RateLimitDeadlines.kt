package de.markusressel.mkdocsrestclient.sync.automerge

/**
 * When the server takes the sync messages of a document again, after it closed a connection with
 * [de.markusressel.mkdocsrestclient.sync.automerge.protocol.CloseCode.RATE_LIMITED] (docs/sync-protocol.md "Limits").
 * Shared by every [AutomergeDocumentSyncManager] of the app, so neither a new editor nor the background upload of the
 * same document connects before that. Times are [android.os.SystemClock.elapsedRealtime].
 */
class RateLimitDeadlines {
    private val until = HashMap<String, Long>()

    @Synchronized
    fun limit(documentId: String, untilMs: Long) {
        until[documentId] = maxOf(untilMs, until[documentId] ?: 0)
    }

    /** @return how long a connection of [documentId] still has to wait, 0 if it may connect now */
    @Synchronized
    fun remainingMs(documentId: String, nowMs: Long): Long {
        val deadline = until[documentId] ?: return 0
        if (deadline <= nowMs) {
            until.remove(documentId)
            return 0
        }
        return deadline - nowMs
    }

    companion object {
        val SHARED = RateLimitDeadlines()
    }
}
