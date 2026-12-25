package org.vetalguru.offlinesync

/** An app's own server, as the sync needs it. The app maps records to its API and back. */
interface SyncServer {
    /**
     * @property cursor give it with the next request.
     * @property more there is more to fetch: ask again at once.
     * @property dropped pushed records that were refused and that the server has no version of.
     */
    data class Answer(val cursor: Long, val more: Boolean, val records: List<Record>, val dropped: List<Key> = emptyList())

    /**
     * Sends [changes] and returns what is new after [cursor]. Throws when the
     * server did not take them. All of them count as sent, so an app leaves
     * out what is not this device's to send, such as a part of an operation
     * whose other part only another person has.
     */
    fun exchange(cursor: Long, changes: List<Record>): Answer
}

/**
 * One device against an app's server: push what the server has not seen, pull
 * what is new, and repeat while either side has more. Each round is applied
 * in one transaction, so a lost connection loses nothing.
 *
 * @param name tells servers and accounts apart, such as the address and the login.
 * @param futureMs how far ahead of now the server accepts a time.
 */
class ServerSync(
    private val store: RecordStore,
    private val server: SyncServer,
    name: String,
    private val batch: Int = 1000,
    private val futureMs: Long = 12L * 3_600_000,
) {
    data class Report(val rounds: Int, val sent: Int, val received: Int)

    private val remote = "server:$name"
    private val state = FolderState(store, remote)

    @Synchronized
    fun sync(): Report {
        store.capFuture(store.now() + futureMs)
        var sent = 0
        var received = 0
        for (round in 1..MAX_ROUNDS) {
            val out = store.pending(remote, state.sent, batch, whole = true)
            val answer = server.exchange(state.cursor(CURSOR), out.records)
            val dropped = answer.dropped.toSet()
            received += store.together {
                state.sent = out.upTo
                state.setCursor(CURSOR, answer.cursor)
                store.mergeDecided(answer.records, out.records.filter { it.key in dropped }, remote)
            }
            sent += out.records.size
            if (!answer.more && !out.more && unsent == 0) return Report(round, sent, received)
        }
        error("the sync did not finish in $MAX_ROUNDS rounds")
    }

    /** How many changes here the server has not seen. */
    val unsent: Int get() = store.unsent(remote, state.sent)

    /** Forgets this server: when it is connected again, everything is new to it. */
    @Synchronized
    fun forget() = state.clear()

    private companion object {
        const val CURSOR = "cursor"
        const val MAX_ROUNDS = 500
    }
}
