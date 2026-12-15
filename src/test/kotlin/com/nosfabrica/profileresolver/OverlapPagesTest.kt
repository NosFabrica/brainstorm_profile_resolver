package com.nosfabrica.profileresolver

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class OverlapPagesTest {
    @Test
    fun laterPagesAreLookedUpWhileASlowOneWaitsButWrittenInOrder() =
        runTest {
            val slow = CompletableDeferred<Unit>()
            val started = mutableListOf<Int>()
            val written = mutableListOf<Int>()
            val pages = (1..3).iterator()
            val run =
                async {
                    overlapPages(
                        inFlight = 3,
                        next = { if (pages.hasNext()) pages.next() else null },
                        lookUp = { page -> started += page; if (page == 1) slow.await(); page * 10 },
                        write = { page, looked -> written += page; assertEquals(page * 10, looked) },
                    )
                }
            repeat(5) { yield() }
            assertEquals(listOf(1, 2, 3), started)
            assertEquals(emptyList(), written, "nothing written before the first page is done")
            slow.complete(Unit)
            run.await()
            assertEquals(listOf(1, 2, 3), written)
        }

    @Test
    fun noMoreThanInFlightPagesAreLookedUpAtOnce() =
        runTest {
            var running = 0
            var most = 0
            val pages = (1..10).iterator()
            overlapPages(
                inFlight = 3,
                next = { if (pages.hasNext()) pages.next() else null },
                lookUp = { running++; most = maxOf(most, running); yield(); yield(); running-- },
                write = { _, _ -> },
            )
            assertEquals(3, most)
        }

    @Test
    fun aFailedPageStopsTheWritesAtIt() =
        runTest {
            val written = mutableListOf<Int>()
            val pages = (1..5).iterator()
            assertFailsWith<IllegalStateException> {
                overlapPages(
                    inFlight = 2,
                    next = { if (pages.hasNext()) pages.next() else null },
                    lookUp = { page -> if (page == 3) error("down") else page },
                    write = { page, _ -> written += page },
                )
            }
            assertEquals(listOf(1, 2), written)
        }

    @Test
    fun aFailedReadStillWritesThePagesBeforeIt() =
        runTest {
            val written = mutableListOf<Int>()
            val pages = (1..5).iterator()
            assertFailsWith<IllegalStateException> {
                overlapPages(
                    inFlight = 4,
                    next = { pages.next().also { if (it == 3) error("relay gone") } },
                    lookUp = { page -> page },
                    write = { page, _ -> written += page },
                )
            }
            assertEquals(listOf(1, 2), written)
        }
}
