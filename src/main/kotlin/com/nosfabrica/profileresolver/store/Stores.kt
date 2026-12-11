package com.nosfabrica.profileresolver.store

import com.nosfabrica.profileresolver.PubkeyRange

/** How a domain has been answering. Shared by the lightning and NIP-05 lookups. */
data class DomainHealth(
    val failures: Int,
    /** Epoch seconds; no request to the domain before this. */
    val retryAt: Long,
)

/** A lightning address's answer, cached so it is fetched once however many users share it. */
data class AddressAnswer(
    val status: LnStatus,
    val signer: String?,
    val checkedAt: Long,
)

enum class LnStatus {
    /** `allowsNostr` and a valid `nostrPubkey`: the signer of this address's zap receipts. */
    OK,

    /** The endpoint answered, but does no zaps. */
    NO_ZAPS,

    /** The server is up and has no such address (404 / 410). */
    NOT_FOUND,

    /** Never fetched: not https, a non-public host, an oversized answer. */
    INVALID,

    /**
     * The server answered, but not about this address: a 403 (often a firewall), another 4xx,
     * a redirect. Retried on a later run like [PENDING], never cached.
     */
    UNKNOWN,

    /** Not settled yet: the domain was down or failed this URL (5xx). Retried on a later run, never cached. */
    PENDING,
    ;

    val isFinal get() = this != PENDING && this != UNKNOWN
}

/**
 * What a NIP-05 check found. Facts only: the GrapeRank worker decides what each costs
 * (brainstorm_server ADR 0006 — `IMPERSONATION` zeroes a score, `NOT_LISTED` halves it).
 */
enum class Nip05Status {
    /** The domain maps the name to this pubkey. */
    VERIFIED,

    /** The domain maps the name to a different pubkey, seen once. Re-checked next run before it counts. */
    SUSPECTED,

    /** The domain maps the name to a different pubkey, on two checks in a row: someone else's name. */
    IMPERSONATION,

    /** The domain answered but does not back the claim: the name is missing from its list, or a 404. */
    NOT_LISTED,

    /** No usable answer, and not the user's doing: a 403, a redirect, an unreadable body, a refused URL. */
    UNKNOWN,

    /** The domain was down or backing off. Retried. */
    PENDING,
    ;

    /** Settled until its re-check slice comes round. `SUSPECTED` is not: it is confirmed or cleared next run. */
    val isFinal get() = this != PENDING && this != SUSPECTED
}

/** The small, fast state: Redis in production. */
interface KeyValueStore {
    fun addressAnswer(url: String): AddressAnswer?

    fun putAddressAnswer(
        url: String,
        answer: AddressAnswer,
    )

    fun domainHealth(domain: String): DomainHealth?

    fun putDomainHealth(
        domain: String,
        health: DomainHealth?,
    )

    /** Epoch seconds the last complete pass (incremental or full) started at. */
    fun cursor(): Long?

    fun putCursor(epochSeconds: Long)

    /** The full pass a run started and did not finish, if any. */
    fun fullPass(): FullPass?

    /** Saves a full pass's progress; null when it is done. */
    fun putFullPass(pass: FullPass?)

    /** Epoch seconds the last finished full pass started at. */
    fun lastFullPassAt(): Long?

    fun putLastFullPassAt(epochSeconds: Long)

    /** Slice passes begun and not finished, by slot. */
    fun slicePasses(): Map<Int, SlicePass>

    /** Saves a slice pass's progress; null when it is done. */
    fun putSlicePass(
        slot: Int,
        pass: SlicePass?,
    )

    /** Slot to the epoch day its last slice pass finished. */
    fun lastSlicePasses(): Map<Int, Long>

    fun putLastSlicePass(
        slot: Int,
        epochDay: Long,
    )
}

/** A full pass in progress: it resumes after [after], the last pubkey it finished. */
data class FullPass(
    val startedAt: Long,
    val after: String,
)

/** A slice pass opened on epoch day [openedOn]: it resumes after [after], the last pubkey it finished. */
data class SlicePass(
    val openedOn: Long,
    val after: String,
)

/** What the graph holds for one user, as this job last wrote it. */
data class UserState(
    val pubkey: String,
    val lnurl: String? = null,
    val lnurlStatus: LnStatus? = null,
    val nip05: String? = null,
    val nip05Status: Nip05Status? = null,
    val nip05CheckedAt: Long? = null,
)

data class LightningWrite(
    val pubkey: String,
    /** Null clears the user's address, status and edge. */
    val lnurl: String?,
    val status: LnStatus?,
    /** The `ZAPS_VIA` target; null leaves the user with no edge. */
    val signer: String?,
)

data class Nip05Write(
    val pubkey: String,
    /** Null clears the user's NIP-05 fields. */
    val nip05: String?,
    val status: Nip05Status?,
    val checkedAt: Long?,
)

/** The graph: Neo4j in production. Only users already in it are touched. */
interface GraphStore {
    /** The users among [pubkeys] the graph holds; anyone else is absent. */
    fun users(pubkeys: List<String>): Map<String, UserState>

    /** Graph pubkeys after [after], in order, at most [limit]. */
    fun pubkeysAfter(
        after: String,
        limit: Int,
    ): List<String>

    /** Users whose lightning lookup is still pending, after [after]. */
    fun pendingLightning(
        after: String,
        limit: Int,
    ): List<UserState>

    /** Users whose NIP-05 is pending, or suspected and last checked at or before [suspectedBefore]; after [after]. */
    fun nip05Unsettled(
        suspectedBefore: Long,
        after: String,
        limit: Int,
    ): List<UserState>

    /** Users with a settled NIP-05 and a pubkey in [range], last checked at or before [checkedBefore]; after [after]. */
    fun nip05Settled(
        range: PubkeyRange,
        checkedBefore: Long,
        after: String,
        limit: Int,
    ): List<UserState>

    fun writeLightning(rows: List<LightningWrite>)

    fun writeNip05(rows: List<Nip05Write>)
}
