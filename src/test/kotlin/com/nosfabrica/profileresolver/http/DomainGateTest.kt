package com.nosfabrica.profileresolver.http

import com.nosfabrica.profileresolver.FakeStore
import com.nosfabrica.profileresolver.store.DomainHealth
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DomainGateTest {
    private var now = 1_000_000L
    private val store = FakeStore()
    private val gate = DomainGate(store, perDomainIntervalMs = 0, maxConcurrent = 4, nowSeconds = { now })

    @Test
    fun aDownDomainIsNotAskedUntilItsBackoffEnds() =
        runTest {
            var calls = 0
            gate.call("down.example") { calls++; FetchResult.DomainDown("timeout") }
            assertEquals(DomainHealth(1, now + 3600), store.domains["down.example"])

            assertNull(gate.call("down.example") { calls++; FetchResult.Ok("") })
            assertEquals(1, calls)

            now += 3601
            gate.call("down.example") { calls++; FetchResult.Ok("") }
            assertEquals(2, calls)
            assertNull(store.domains["down.example"], "an answer clears the backoff")
        }

    @Test
    fun backoffGrowsToWeekly() {
        assertEquals(listOf(1L, 6, 24, 72, 168, 168), (1..6).map { DomainGate.backoffSeconds(it) / 3600 })
    }

    @Test
    fun anotherRunRespectsTheStoredBackoff() =
        runTest {
            store.domains["down.example"] = DomainHealth(2, now + 100)
            var called = false
            assertNull(gate.call("down.example") { called = true; FetchResult.Ok("") })
            assertTrue(!called)
        }

    @Test
    fun aMissingAddressDoesNotMarkTheDomainDown() =
        runTest {
            gate.call("up.example") { FetchResult.AddressGone(404) }
            assertNull(store.domains["up.example"])
        }

    @Test
    fun aServerErrorDoesNotMarkTheDomainDown() =
        runTest {
            gate.call("up.example") { FetchResult.ServerError(500) }
            assertNull(store.domains["up.example"])
        }

    @Test
    fun aRunOfServerErrorsBacksTheDomainOff() =
        runTest {
            var calls = 0
            repeat(DomainGate.SERVER_ERRORS_TO_BACK_OFF) { gate.call("broken.example") { calls++; FetchResult.ServerError(502) } }
            assertEquals(DomainHealth(1, now + 3600), store.domains["broken.example"])

            assertNull(gate.call("broken.example") { calls++; FetchResult.Ok("") })
            assertEquals(DomainGate.SERVER_ERRORS_TO_BACK_OFF, calls)
        }

    @Test
    fun anyOtherAnswerResetsTheServerErrorRun() =
        runTest {
            repeat(DomainGate.SERVER_ERRORS_TO_BACK_OFF - 1) { gate.call("flaky.example") { FetchResult.ServerError(500) } }
            gate.call("flaky.example") { FetchResult.AddressGone(404) }
            repeat(DomainGate.SERVER_ERRORS_TO_BACK_OFF - 1) { gate.call("flaky.example") { FetchResult.ServerError(500) } }
            assertNull(store.domains["flaky.example"])
        }

    @Test
    fun serverErrorsKeepTheStoredBackoffSoItGrows() =
        runTest {
            store.domains["broken.example"] = DomainHealth(1, now - 1)
            gate.call("broken.example") { FetchResult.ServerError(500) }
            assertEquals(DomainHealth(1, now - 1), store.domains["broken.example"], "a 5xx is not an answer")

            repeat(DomainGate.SERVER_ERRORS_TO_BACK_OFF - 1) { gate.call("broken.example") { FetchResult.ServerError(500) } }
            assertEquals(DomainHealth(2, now + 6 * 3600), store.domains["broken.example"])
        }

    @Test
    fun theGateKeyIsTheHostOkHttpDials() {
        assertEquals("wallet.example", domainOf("https://Wallet.Example./.well-known/lnurlp/a"))
        assertEquals("wallet.example", domainOf("https://wallet.example:443/x"))
        assertNull(domainOf("not a url"))
    }
}
