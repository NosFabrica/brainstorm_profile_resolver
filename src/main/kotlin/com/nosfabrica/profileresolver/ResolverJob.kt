package com.nosfabrica.profileresolver

import com.nosfabrica.profileresolver.profiles.ProfileSource
import com.nosfabrica.profileresolver.store.FullPass
import com.nosfabrica.profileresolver.store.GraphStore
import com.nosfabrica.profileresolver.store.KeyValueStore
import com.nosfabrica.profileresolver.store.SlicePass
import org.slf4j.LoggerFactory

/**
 * One nightly run:
 * 1. slice passes — tonight's slice of settled NIP-05s, then up to [maxSlicePasses] - 1 slices
 *    left unfinished or missed, oldest first, each resuming where it stopped; first, so a long
 *    full pass can't hold them up;
 * 2. profiles — a full pass over every graph user's profile, or only those changed since the
 *    last complete pass;
 * 3. retries — lightning lookups a down domain left pending, and pending or suspected NIP-05s.
 *
 * A full pass runs on the first run, in FULL mode, and every [fullPassEverySeconds]: the
 * incremental walk sees only changed profiles, so a user who joins the graph with an old profile
 * is first read by a full pass. A full pass that outlives its run resumes where it stopped.
 */
class ResolverJob(
    private val mode: Config.Mode,
    private val graph: GraphStore,
    private val store: KeyValueStore,
    private val source: ProfileSource,
    private val resolver: ProfileResolver,
    private val batchSize: Int = 500,
    /** Re-read this much before the cursor: a profile stored late can carry an earlier timestamp. */
    private val overlapSeconds: Long = 3600,
    /** Null: only the first run and FULL mode do a full pass. */
    private val fullPassEverySeconds: Long? = 7 * 86_400,
    private val maxSlicePasses: Int = 3,
    private val timings: RunTimings = RunTimings(),
) {
    private val log = LoggerFactory.getLogger(ResolverJob::class.java)

    suspend fun run(startedAt: Long) {
        val day = startedAt / 86_400
        openSlicePasses(day)
        timings.stage("slices") { slicePasses(day) }
        val cursor = store.cursor()
        val unfinished = store.fullPass()
        val lastFull = store.lastFullPassAt()
        val fullDue = fullPassEverySeconds != null && (lastFull == null || startedAt - lastFull >= fullPassEverySeconds)
        if (unfinished != null || mode == Config.Mode.FULL || cursor == null || fullDue) {
            val pass = unfinished ?: FullPass(startedAt, "")
            log.info("full pass over every graph user (cursor={}, started={}, after='{}')", cursor, pass.startedAt, pass.after)
            timings.stage("fullPass") { fullPass(pass) }
        } else {
            timings.stage("incremental") { incremental(cursor, startedAt) }
        }
        timings.stage("retries") { resolver.retryDue(batchSize) }
        resolver.finish()
        timings.logTopDomains()
        log.info("done: {} took {}", resolver.tally, timings.summary())
    }

    private suspend fun incremental(
        cursor: Long,
        startedAt: Long,
    ) {
        val changed = timings.section("relayFetch") { source.changedSince(cursor - overlapSeconds) }
        // The walk is newest-first and can hold an author twice; keep each author's newest
        // across the whole walk, or an older profile in a later batch would undo a newer one.
        val latest = changed.profiles.groupBy { it.pubkey }.map { (_, p) -> p.maxBy { it.createdAt } }
        log.info("{} profiles changed since {} (walk ended {})", latest.size, cursor - overlapSeconds, changed.end)
        val pages = latest.chunked(batchSize).iterator()
        resolver.processPages({ if (pages.hasNext()) Unit to pages.next() else null })
        // Only a walk the relay drained proves nothing older is missing; otherwise the
        // next run reads the same window again.
        if (changed.complete) store.putCursor(startedAt)
    }

    /**
     * Opens every slice whose night has come since its last pass: tonight's, and any a missed
     * night skipped. Done first, so a run that dies at any step leaves them to the next.
     */
    private fun openSlicePasses(day: Long) {
        var last = store.lastSlicePasses()
        if (last.isEmpty()) {
            // First run: only tonight's slice is due.
            (0 until RecheckSlice.DAYS).forEach { store.putLastSlicePass(it, RecheckSlice.lastNight(it, day - 1)) }
            last = store.lastSlicePasses()
        }
        val open = store.slicePasses()
        for (slot in 0 until RecheckSlice.DAYS) {
            val night = RecheckSlice.lastNight(slot, day)
            // A pass opened before this night is a cycle old: start it again from the top.
            if ((last[slot] ?: Long.MIN_VALUE) < night && (open[slot]?.openedOn ?: Long.MIN_VALUE) < night) {
                store.putSlicePass(slot, SlicePass(day, ""))
            }
        }
    }

    private suspend fun slicePasses(day: Long) {
        val open = store.slicePasses()
        val today = RecheckSlice.slotOf(day)
        val behind = (open.keys - today).sortedByDescending { day - RecheckSlice.lastNight(it, day) }
        for (slot in (listOfNotNull(today.takeIf { it in open }) + behind).take(maxSlicePasses)) {
            val pass = open.getValue(slot)
            log.info("slice pass {} from '{}'", slot, pass.after)
            resolver.recheck(RecheckSlice.rangeOf(slot), pass.after, batchSize) { store.putSlicePass(slot, pass.copy(after = it)) }
            store.putLastSlicePass(slot, day)
            store.putSlicePass(slot, null)
        }
    }

    private suspend fun fullPass(pass: FullPass) {
        store.putFullPass(pass)
        var after = pass.after
        resolver.processPages(
            next = {
                timings.section("graphRead") { graph.pubkeysAfter(after, batchSize) }.takeIf { it.isNotEmpty() }?.let { page ->
                    after = page.last()
                    page.last() to timings.section("relayFetch") { source.byAuthors(page) }
                }
            },
            // Resume after a page only once it and every page before it are written.
            written = { last -> store.putFullPass(pass.copy(after = last)) },
        )
        store.putFullPass(null)
        store.putLastFullPassAt(pass.startedAt)
        // Profiles that changed behind the pass after it began are read by the next incremental run.
        store.putCursor(pass.startedAt)
    }
}
