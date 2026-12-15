package com.nosfabrica.profileresolver

import com.nosfabrica.profileresolver.lightning.LightningResolver
import com.nosfabrica.profileresolver.nip05.Nip05Check
import com.nosfabrica.profileresolver.nip05.Nip05Verifier
import com.nosfabrica.profileresolver.profiles.ProfileFields
import com.nosfabrica.profileresolver.store.GraphStore
import com.nosfabrica.profileresolver.store.LightningWrite
import com.nosfabrica.profileresolver.store.LnStatus
import com.nosfabrica.profileresolver.store.Nip05Status
import com.nosfabrica.profileresolver.store.Nip05Write
import com.nosfabrica.profileresolver.store.UserState
import com.vitorpamplona.quartz.nip05DnsIdentifiers.Nip05Id
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.slf4j.LoggerFactory
import java.util.concurrent.ConcurrentHashMap

private fun <T> Iterator<T>.nextOrNull(): T? = if (hasNext()) next() else null

/** Counts for the run's log line. */
data class Tally(
    var profiles: Int = 0,
    var notInGraph: Int = 0,
    var lightningResolved: Int = 0,
    var lightningCleared: Int = 0,
    var nip05Checked: Int = 0,
    var nip05Cleared: Int = 0,
    var nip05Impersonations: Int = 0,
    var nip05DomainsDoubted: Int = 0,
) {
    override fun toString() =
        "profiles=$profiles notInGraph=$notInGraph lightningResolved=$lightningResolved " +
            "lightningCleared=$lightningCleared nip05Checked=$nip05Checked nip05Cleared=$nip05Cleared " +
            "nip05Impersonations=$nip05Impersonations nip05DomainsDoubted=$nip05DomainsDoubted"
}

/**
 * Turns profiles into what the graph holds about them: a `ZAPS_VIA` edge
 * to the key that signs each user's zap receipts, and each user's NIP-05 verification.
 *
 * Only users already in the graph are touched, and only what changed is looked up: an
 * address the graph already settled for that user is not fetched again.
 */
class ProfileResolver(
    private val graph: GraphStore,
    private val lightning: LightningResolver,
    private val nip05: Nip05Verifier,
    private val nowSeconds: () -> Long = { System.currentTimeMillis() / 1000 },
    /** A domain with at least this many "listed to another key" answers in a run... */
    private val doubtMinimum: Int = 10,
    /** ...making up at least this share of its checks, is doubted rather than believed. */
    private val doubtShare: Double = 0.5,
    /**
     * A suspicion is confirmed only by a check at least this much later: a SUSPECTED user is
     * not due again sooner, so the retry pass can't confirm what the profile pass just found.
     */
    private val confirmGapSeconds: Long = 12 * 3600,
    /** A settled name checked more recently than this is skipped by its slice. */
    private val recheckMinAgeSeconds: Long = 7 * 86_400,
    private val timings: RunTimings = RunTimings(),
    /** Pages looked up at once; still written one at a time, in order. 1: one page at a time. */
    private val pagesInFlight: Int = 4,
) {
    private val log = LoggerFactory.getLogger(ProfileResolver::class.java)

    val tally = Tally()

    /** Per domain, this run's checks and how many named someone else: (checks, others). */
    private val domainChecks = ConcurrentHashMap<String, Pair<Int, Int>>()
    private val doubted = ConcurrentHashMap.newKeySet<String>()

    /** Suspicions written this run, by domain: undone in [finish] if their domain is doubted later. */
    private val suspicions = ConcurrentHashMap<String, MutableMap<String, Nip05Write>>()

    /** One batch of profiles, newest per author kept. */
    suspend fun process(profiles: List<ProfileFields>) = processPages(listOf(Unit to profiles).iterator()::nextOrNull)

    /**
     * Batches of profiles from [next], each keyed by its caller, [pagesInFlight] looked up at once;
     * [written] gets each batch's key once it and every batch before it are written.
     */
    suspend fun <K> processPages(
        next: suspend () -> Pair<K, List<ProfileFields>>?,
        written: (K) -> Unit = {},
    ) = overlap(
        next = { next()?.let { (key, profiles) -> key to prepare(profiles) } },
        lookUp = { (_, page) -> page.lookUp() },
        write = { (key, _), looked -> write(looked); written(key) },
    )

    /** Lightning lookups a down domain left pending, and pending and suspected NIP-05s. */
    suspend fun retryDue(pageSize: Int = 500) {
        var after = ""
        overlap(
            next = { readPage { graph.pendingLightning(after, pageSize) }?.also { after = it.last().pubkey } },
            lookUp = { page -> Looked(lightning = coroutineScope { page.map { async { resolveLightning(it.pubkey, it.lnurl!!) } }.awaitAll() }) },
            write = { _, looked -> write(looked) },
        )
        after = ""
        overlap(
            next = { readPage { graph.nip05Unsettled(nowSeconds() - confirmGapSeconds, after, pageSize) }?.also { after = it.last().pubkey } },
            lookUp = { page -> lookUpNip05(page) },
            write = { _, looked -> write(looked) },
        )
    }

    /** Re-checks the settled names in [range] after [after], reporting each written page's last pubkey. */
    suspend fun recheck(
        range: PubkeyRange,
        after: String,
        pageSize: Int = 500,
        finished: (String) -> Unit = {},
    ) {
        var from = after
        overlap(
            next = { readPage { graph.nip05Settled(range, nowSeconds() - recheckMinAgeSeconds, from, pageSize) }?.also { from = it.last().pubkey } },
            lookUp = { page -> lookUpNip05(page) },
            write = { page, looked -> write(looked); finished(page.last().pubkey) },
        )
    }

    private suspend fun <P> overlap(
        next: suspend () -> P?,
        lookUp: suspend (P) -> Looked,
        write: suspend (P, Looked) -> Unit,
    ) = overlapPages(pagesInFlight, next, lookUp, write, waitFor = { timings.section("lookups", it) })

    private suspend fun readPage(read: suspend () -> List<UserState>): List<UserState>? =
        timings.section("graphRead") { read() }.takeIf { it.isNotEmpty() }?.also { timings.page(it.size) }

    /** A batch read against the graph, its lookups not yet made. */
    private inner class Prepared(
        val profiles: Int,
        val notInGraph: Int,
        val lightning: List<Pair<String, String?>>,
        val nip05Cleared: List<Nip05Write>,
        val toVerify: List<Pair<UserState, Nip05Id>>,
    ) {
        suspend fun lookUp(): Looked =
            coroutineScope {
                val lightningJobs =
                    lightning.map { (pubkey, wanted) ->
                        async { if (wanted == null) LightningWrite(pubkey, null, null, null) else resolveLightning(pubkey, wanted) }
                    }
                // A domain with many names in this batch may answer them all with one list.
                nip05.prefetch(toVerify.map { it.second })
                val checks = toVerify.map { (user, id) -> async { user to (id to nip05.verify(id, user.pubkey)) } }
                Looked(profiles, notInGraph, lightningJobs.awaitAll(), nip05Cleared, checks.awaitAll())
            }
    }

    /** Lookups done, waiting their turn to be written. */
    private class Looked(
        val profiles: Int = 0,
        val notInGraph: Int = 0,
        val lightning: List<LightningWrite> = emptyList(),
        val nip05Cleared: List<Nip05Write> = emptyList(),
        val checks: List<Pair<UserState, Pair<Nip05Id, Nip05Check>>> = emptyList(),
    )

    private suspend fun prepare(profiles: List<ProfileFields>): Prepared {
        val latest = profiles.groupBy { it.pubkey }.mapValues { (_, p) -> p.maxBy { it.createdAt } }
        val users = timings.section("graphRead") { graph.users(latest.keys.toList()) }
        timings.page(latest.size)
        val lightning =
            users.values.mapNotNull { user ->
                val wanted = latest.getValue(user.pubkey).lnurl
                when {
                    wanted == null && user.lnurl == null -> null
                    wanted == user.lnurl && user.lnurlStatus?.isFinal == true -> null
                    else -> user.pubkey to wanted
                }
            }
        val nip05Cleared = mutableListOf<Nip05Write>()
        val toVerify = mutableListOf<Pair<UserState, Nip05Id>>()
        for (user in users.values) {
            val wanted = latest.getValue(user.pubkey).nip05
            when {
                wanted == null && user.nip05 == null -> {}
                wanted == null -> nip05Cleared += Nip05Write(user.pubkey, null, null, null)
                wanted.toValue() == user.nip05 && !nip05Due(user) -> {}
                else -> toVerify += user to wanted
            }
        }
        return Prepared(latest.size, latest.size - users.size, lightning, nip05Cleared, toVerify)
    }

    private suspend fun lookUpNip05(page: List<UserState>): Looked =
        coroutineScope {
            val due = page.mapNotNull { user -> user.nip05?.let { Nip05Id.parse(it) }?.let { user to it } }
            nip05.prefetch(due.map { it.second })
            Looked(checks = due.map { (user, id) -> async { user to (id to nip05.verify(id, user.pubkey)) } }.awaitAll())
        }

    /** Settling reads and moves this run's per-domain counts: one batch at a time, in order. */
    private suspend fun write(looked: Looked) {
        tally.profiles += looked.profiles
        tally.notInGraph += looked.notInGraph
        timings.section("graphWrite") {
            writeLightning(looked.lightning)
            writeNip05(looked.nip05Cleared + settle(looked.checks))
        }
    }

    /**
     * Ends the run: a domain doubted only once its names had come in across many batches
     * still had suspicions written before then; those become [Nip05Status.UNKNOWN] too.
     */
    fun finish() {
        val written = doubted.flatMap { domain -> suspicions.remove(domain)?.values.orEmpty() }
        if (written.isEmpty()) return
        // Only what still stands: a later write this run may have replaced it.
        val now = graph.users(written.map { it.pubkey })
        val undone = written.filter { w -> now[w.pubkey]?.let { it.nip05 == w.nip05 && it.nip05Status == w.status } == true }
        graph.writeNip05(undone.map { it.copy(status = Nip05Status.UNKNOWN) })
        tally.nip05Impersonations -= undone.count { it.status == Nip05Status.IMPERSONATION }
    }

    private suspend fun resolveLightning(
        pubkey: String,
        lnurl: String,
    ): LightningWrite {
        val answer = lightning.resolve(lnurl)
        // A user's own key signing their receipts says nothing about anyone else.
        val signer = answer.signer?.takeIf { answer.status == LnStatus.OK && it != pubkey }
        return LightningWrite(pubkey, lnurl, answer.status, signer)
    }

    /**
     * Checks into statuses. A name listed to another key is only [Nip05Status.SUSPECTED] the first
     * time, and becomes [Nip05Status.IMPERSONATION] when a check at least [confirmGapSeconds] later
     * agrees — one bad answer from a domain must not zero anyone. A domain answering "someone
     * else's" for many of its names in a run is doubted instead: that is a domain fault, not a
     * crowd of impersonators. The count spans the run, not the batch: a full pass walks users by
     * pubkey, so one domain's names arrive a few per batch.
     */
    private fun settle(checks: List<Pair<UserState, Pair<Nip05Id, Nip05Check>>>): List<Nip05Write> {
        checks.groupBy({ it.second.first.domain }, { it.second.second }).forEach { (domain, results) ->
            val (total, others) =
                domainChecks.merge(domain, results.size to results.count { it == Nip05Check.LISTED_TO_OTHER }) { a, b ->
                    (a.first + b.first) to (a.second + b.second)
                }!!
            if (others >= doubtMinimum && others >= doubtShare * total && doubted.add(domain)) {
                log.warn("NIP-05 domain {} named someone else for {} of {} names; not penalising them", domain, others, total)
                tally.nip05DomainsDoubted++
            }
        }

        val now = nowSeconds()
        return checks.map { (user, check) ->
            val (id, result) = check
            val status =
                when (result) {
                    Nip05Check.VERIFIED -> Nip05Status.VERIFIED
                    Nip05Check.NOT_LISTED -> Nip05Status.NOT_LISTED
                    Nip05Check.UNKNOWN -> Nip05Status.UNKNOWN
                    Nip05Check.PENDING -> Nip05Status.PENDING
                    Nip05Check.LISTED_TO_OTHER ->
                        when {
                            id.domain in doubted -> Nip05Status.UNKNOWN
                            // A suspicion is due again only [confirmGapSeconds] after it was written.
                            user.nip05 == id.toValue() &&
                                (user.nip05Status == Nip05Status.SUSPECTED || user.nip05Status == Nip05Status.IMPERSONATION) ->
                                Nip05Status.IMPERSONATION
                            else -> Nip05Status.SUSPECTED
                        }
                }
            if (status == Nip05Status.IMPERSONATION) tally.nip05Impersonations++
            Nip05Write(user.pubkey, id.toValue(), status, now).also { write ->
                val held = suspicions[id.domain]
                if (status == Nip05Status.SUSPECTED || status == Nip05Status.IMPERSONATION) {
                    suspicions.computeIfAbsent(id.domain) { ConcurrentHashMap() }[user.pubkey] = write
                } else {
                    held?.remove(user.pubkey)
                }
            }
        }
    }

    /** Unsettled: a settled name waits for its re-check slice, even when a full pass walks past it. */
    private fun nip05Due(user: UserState): Boolean =
        when (user.nip05Status) {
            null, Nip05Status.PENDING -> true
            Nip05Status.SUSPECTED -> (user.nip05CheckedAt ?: 0) <= nowSeconds() - confirmGapSeconds
            else -> false
        }

    private fun writeLightning(rows: List<LightningWrite>) {
        if (rows.isEmpty()) return
        graph.writeLightning(rows)
        tally.lightningResolved += rows.count { it.lnurl != null }
        tally.lightningCleared += rows.count { it.lnurl == null }
    }

    private fun writeNip05(rows: List<Nip05Write>) {
        if (rows.isEmpty()) return
        graph.writeNip05(rows)
        tally.nip05Checked += rows.count { it.nip05 != null }
        tally.nip05Cleared += rows.count { it.nip05 == null }
    }
}
