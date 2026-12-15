package com.nosfabrica.profileresolver

import com.nosfabrica.profileresolver.http.FetchResult
import org.slf4j.LoggerFactory
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Where a run's time goes, for the log only: wall time per stage, the sections on its serial
 * path (reads, writes, and the wait for the oldest page's lookups, so their sums add up to the
 * stage), and each domain's lookups. Nothing here changes what the run does.
 */
class RunTimings(
    private val progressEveryPages: Int = 50,
    private val nanos: () -> Long = System::nanoTime,
) {
    private val log = LoggerFactory.getLogger(RunTimings::class.java)

    private class Stage(
        val name: String,
        val startedAt: Long,
    ) {
        val sections = ConcurrentHashMap<String, AtomicLong>()
        val pages = AtomicInteger()
        val users = AtomicInteger()
        var tookNs = 0L
    }

    private class DomainTime {
        val requests = AtomicInteger()
        val waitNs = AtomicLong()
        val fetchNs = AtomicLong()
        val failed = AtomicInteger()
        val skipped = AtomicInteger()
    }

    private val stages = mutableListOf<Stage>()

    @Volatile
    private var current: Stage? = null
    private val domains = ConcurrentHashMap<String, DomainTime>()

    suspend fun <T> stage(
        name: String,
        block: suspend () -> T,
    ): T {
        val stage = Stage(name, nanos()).also { synchronized(stages) { stages += it } }
        current = stage
        try {
            return block()
        } finally {
            stage.tookNs = nanos() - stage.startedAt
            current = null
            log.info("stage {} took {}: {}", name, seconds(stage.tookNs), describe(stage))
        }
    }

    suspend fun <T> section(
        name: String,
        block: suspend () -> T,
    ): T {
        val start = nanos()
        try {
            return block()
        } finally {
            current?.sections?.computeIfAbsent(name) { AtomicLong() }?.addAndGet(nanos() - start)
        }
    }

    fun page(users: Int) {
        val stage = current ?: return
        stage.users.addAndGet(users)
        val pages = stage.pages.incrementAndGet()
        if (pages % progressEveryPages == 0) {
            val minutes = (nanos() - stage.startedAt) / 60e9
            log.info("{}: {} pages, {} users, {} pages/min", stage.name, pages, stage.users.get(), String.format(Locale.ROOT, "%.1f", pages / minutes))
        }
    }

    /** One [DomainGate] call: [waitNs] for its turn, then [fetchNs] fetching; a null [result] was skipped as down. */
    fun domain(
        domain: String,
        waitNs: Long,
        fetchNs: Long,
        result: FetchResult?,
    ) {
        val time = domains.computeIfAbsent(domain) { DomainTime() }
        if (result == null) {
            time.skipped.incrementAndGet()
            return
        }
        time.requests.incrementAndGet()
        time.waitNs.addAndGet(waitNs)
        time.fetchNs.addAndGet(fetchNs)
        if (result is FetchResult.DomainDown || result is FetchResult.ServerError) time.failed.incrementAndGet()
    }

    /** The stages, for the run's last line. */
    fun summary(): String = synchronized(stages) { stages.joinToString(" ") { "${it.name}=${seconds(it.tookNs)}" } }

    /** The domains that took the most lookup time, waiting and fetching together. */
    fun logTopDomains(limit: Int = 10) {
        domains.entries
            .sortedByDescending { it.value.waitNs.get() + it.value.fetchNs.get() }
            .take(limit)
            .forEach { (domain, t) ->
                log.info(
                    "domain {}: {} requests, waited {}, fetched {}, {} down or 5xx, {} skipped while down",
                    domain,
                    t.requests.get(),
                    seconds(t.waitNs.get()),
                    seconds(t.fetchNs.get()),
                    t.failed.get(),
                    t.skipped.get(),
                )
            }
    }

    private fun describe(stage: Stage): String {
        val sections = stage.sections.entries.sortedBy { it.key }.joinToString(" ") { "${it.key}=${seconds(it.value.get())}" }
        return "${stage.pages.get()} pages, ${stage.users.get()} users; $sections"
    }

    private fun seconds(ns: Long) = String.format(Locale.ROOT, "%.1fs", ns / 1e9)
}
