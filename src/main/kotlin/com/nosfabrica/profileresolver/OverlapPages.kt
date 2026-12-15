package com.nosfabrica.profileresolver

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * Pages read one at a time, looked up up to [inFlight] at once, written one at a time in read
 * order: a page held up by a slow domain holds up only the writes after it, not the lookups.
 * [next] and [write] run on the caller's coroutine, never beside each other, so graph access
 * stays serial. A failed lookup stops the writes at its page and is thrown; a failed read is
 * thrown after the pages read before it are written.
 */
suspend fun <P, R> overlapPages(
    inFlight: Int,
    next: suspend () -> P?,
    lookUp: suspend (P) -> R,
    write: suspend (P, R) -> Unit,
    /** Wraps the writer's wait for the oldest page's lookups: where a slow page shows. */
    waitFor: suspend (suspend () -> R) -> R = { it() },
) = coroutineScope {
    require(inFlight >= 1)
    val queue = ArrayDeque<Pair<P, Deferred<R>>>()
    suspend fun writeOldest() = queue.removeFirst().let { (page, looked) -> write(page, waitFor { looked.await() }) }
    while (true) {
        val page =
            try {
                next()
            } catch (e: Throwable) {
                while (queue.isNotEmpty()) writeOldest()
                throw e
            } ?: break
        queue.addLast(page to async { lookUp(page) })
        if (queue.size >= inFlight) writeOldest()
    }
    while (queue.isNotEmpty()) writeOldest()
}
