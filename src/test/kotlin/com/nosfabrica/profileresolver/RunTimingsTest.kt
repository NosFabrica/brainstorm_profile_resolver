package com.nosfabrica.profileresolver

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class RunTimingsTest {
    private var now = 0L
    private val timings = RunTimings(nanos = { now })

    @Test
    fun eachStageIsTimedInOrder() =
        runBlocking {
            timings.stage("slices") { now += 2_000_000_000 }
            timings.stage("retries") {
                timings.section("lookups") { now += 500_000_000 }
                timings.page(10)
            }
            assertEquals("slices=2.0s retries=0.5s", timings.summary())
        }

    @Test
    fun aStageThatThrowsIsStillTimed() =
        runBlocking {
            runCatching { timings.stage("fullPass") { now += 1_000_000_000; error("relay gone") } }
            assertEquals("fullPass=1.0s", timings.summary())
        }
}
