# brainstorm_profile_resolver

A nightly job that reads nostr profiles (kind 0) from our search relay and resolves what they
point to off-nostr, writing the answers into Brainstorm's graph:

- **Lightning (NIP-57).** A profile's `lud16` (else `lud06`) leads to an LNURL-pay endpoint whose
  `nostrPubkey` signs that user's zap receipts. The user chose that signer, so GrapeRank treats it
  like a kind-10040 designation: a `ZAPS_VIA` edge every Observer's run reads, rated 0.95; an
  Observer's own signer is pinned at rank 95.
- **NIP-05.** A profile's `nip05` is checked against the domain's `/.well-known/nostr.json`; the
  verdict is stored on the user's node. GrapeRank uses it only against the user: someone claiming a
  name the domain gives to another key is scored zero, and a claim the domain does not back is
  halved (brainstorm_server ADR 0006). A verified NIP-05, or none, changes nothing.

It touches only users already in the graph, and looks up only what changed.

## What it writes

The other Brainstorm services depend on these names, so they are a contract.

**Neo4j**, on `(:NostrUser {pubkey})` nodes:

| Property / edge | Meaning |
|---|---|
| `lnurl` | The LNURL-pay URL the user's lightning address resolves to. |
| `lnurl_status` | `OK`, `NO_ZAPS`, `NOT_FOUND` (404 or 410), `INVALID` (never fetched: a refused URL); or, retried each run, `PENDING` (the domain was down, or a 5xx) and `UNKNOWN` (a 403, a redirect or another 4xx — usually a firewall, not the user's doing). |
| `-[:ZAPS_VIA]->(:NostrUser)` | The key that signs the user's zap receipts. Present only for `OK`, and never to the user's own key. |
| `nip05` | The user's NIP-05 identifier, lowercased. |
| `nip05_status` | `VERIFIED`; `SUSPECTED` (the domain lists the name under another key, seen once — re-checked at least 12 h later); `IMPERSONATION` (the same on two checks in a row); `NOT_LISTED` (the domain answered without the name, or a 404 or 410); `UNKNOWN` (a 403, redirect, unreadable answer, a non-key in `names`, or a refused URL — not the user's doing); or `PENDING` (domain down, or a 5xx). The GrapeRank worker zeroes `IMPERSONATION` and halves `NOT_LISTED` (brainstorm_server ADR 0006). |
| `nip05_checked_at` | Epoch seconds of the last check. |
| `user_id` on a zap signer | The signer's id from `nostr_user` (below). Set only where the node has none. |

**User ids.** A zap signer can be a key the graph has never seen, and it is scored, so the node
this job creates for it needs a `user_id`. The id rule, the same for every writer of user nodes
(brainstorm_server ADR 0009): ask the Scorecard database's `nostr_user` table for the ids
(insert the pubkeys that are missing, read all back), commit, then write the node, setting
`user_id` only where there is none. A signer already holding a different id fails the batch.
The table is the contract; brainstorm_server owns its schema.

**Redis:**

| Key | Meaning |
|---|---|
| `lnurl:<sha256(url)>` | HASH caching an address's answer (`status`, `signer`, `checked_at`, `url`). |
| `resolver_domain:<domain>` | HASH of a failing domain's `failures` and `retry_at`. |
| `profile_resolver:cursor` | Epoch seconds the last complete pass started. |
| `profile_resolver:full_pass` | HASH of an unfinished full pass (`started_at`, `after`): the next run resumes it. |
| `profile_resolver:last_full_pass` | Epoch seconds the last finished full pass started. |
| `profile_resolver:slice_pass` | HASH of unfinished slice passes: slot to `<day opened>:<last pubkey done>`. |
| `profile_resolver:last_slice_pass` | HASH of slot to the epoch day its last slice pass finished. |

## How a run goes

1. **Slice passes.** As it starts, a run opens every slice whose night has come since its last
   pass: tonight's, and any whose night was missed or whose run died. It does tonight's slice
   and up to two of the others, oldest first, each resuming after the last page it finished
   (one opened before its current night starts again from the top), before anything else, so a
   long full pass can't hold them up. A finished slice is dropped
   from `slice_pass` and its day written to `last_slice_pass`.
2. **Profiles.** A full pass reads every graph user's profile by author, 500 per request: on the
   first run, with `RESOLVER_MODE=FULL`, and weekly (`FULL_PASS_EVERY_DAYS`), since a user who
   joins the graph with an old profile shows up in no incremental walk. A full pass that outlives
   its run resumes where it stopped. Other runs read only profiles changed since the cursor (minus
   an hour of overlap), paged newest-first with Quartz's `fetchAllPagesResuming`, which carries on from where it got to when the connection drops, newest per author kept. Reads are unranked
   (`include:spam`) — lookups, not searches. No signature checks: we run the relay and it verifies
   what it stores. The cursor advances only when the relay drained the window.
3. **Lookups.** For each graph user whose address or NIP-05 changed:
   - **Each lightning address is fetched once.** Users sharing an address share one request and
     one cached answer; an address is fetched again only when a user's address changes.
   - **A domain that is down is left alone.** A connection failure, timeout, TLS error, 429 or 408
     backs the whole domain off — 1 h, 6 h, 1 day, 3 days, then weekly — and its addresses stay
     `PENDING`. A 5xx leaves only that address `PENDING`: a profile anyone writes can point at a
     path that fails, and that must not back off the domain for everyone on it. 20 in a row with
     no other answer between back the domain off the same way. A 404 means the
     server is up; only that address is `NOT_FOUND`.
   - **At most one request per domain per 500 ms**, and 16 in flight overall.
   - **A name listed under another key is only `SUSPECTED` at first**, and becomes `IMPERSONATION` when a
     check at least 12 hours later agrees. A domain that names someone else for at least 10 of a run's
     checks, and at least half of them, is doubted instead (`UNKNOWN`, including suspicions written earlier
     in the run): that is a broken domain, not a crowd of impersonators.
   - **A settled NIP-05 is re-checked every 30 days, by pubkey slice**: domains add and drop
     names. The pubkey space is cut into 30 equal ranges by its first four hex digits, and each
     night re-checks range `epochDay mod 30`, so the re-checks never bunch up on one night. A name
     checked in the last 7 days is skipped until its slice comes round again. The profile pass
     checks only new, changed and unsettled names. Each name is checked with
     `?name=`, the form every domain we surveyed answers. A domain with 20 or more names due in a
     batch is first asked once per run for its whole list (the bare `nostr.json`, up to 2 MB), which
     then answers the names it holds. Few domains serve a usable one — of 40 surveyed (2026-10-27),
     the biggest (primal.net, fountain.fm) return an empty list, some refuse it, coinos.io's is
     partial, and the mostr bridges' run to megabytes — so a name missing from a list is always
     asked for itself, and an empty, refused or oversized list costs one request and changes nothing.
4. **Retries.** `PENDING` addresses and NIP-05s, and suspicions past the 12-hour gap, are looked
   up again.

## The outbound fetch

Addresses come from profiles anyone can write, so every GET is fenced: https on port 443 only, no
redirects, a 64 KB body cap, and hosts that resolve only to public addresses. The address fence is
Quartz's `publicAddressesOnly(direct = true)` (2.6.0+): host names resolve only when every
address is public, and OkHttp connects to exactly those, so a host cannot pass the check and then
rebind to an internal address; IP-literal hosts, which OkHttp never sends to the resolver, are
checked on their own; and the client never uses a proxy, which would bypass the check.
`FencedHttp` turns each outcome into what the resolvers act on (down, gone, refused, a 5xx).

## Running

```sh
./gradlew test
./gradlew run   # needs the environment below
```

| Variable | Default | |
|---|---|---|
| `NEO4J_URL`, `NEO4J_USERNAME`, `NEO4J_PASSWORD` | — | Same names as the GrapeRank worker. |
| `REDIS_HOST`, `REDIS_PORT` | — | |
| `SEARCH_RELAY_URL` | `wss://search.brainstorm.world` | |
| `RESOLVER_MODE` | `INCREMENTAL` | `FULL` re-reads every graph user's profile. |
| `PER_DOMAIN_INTERVAL_MS` | `500` | |
| `MAX_CONCURRENT_LOOKUPS` | `16` | |
| `PAGES_IN_FLIGHT` | `4` | Pages of users looked up at once, so a slow domain doesn't hold up the pages after it. Written one at a time, in order; progress is saved only past written pages. `1`: one page at a time. |
| `FULL_PASS_EVERY_DAYS` | `7` | `0` leaves full passes to the first run and `FULL` mode. |
| `SCORECARD_DB_HOST`, `SCORECARD_DB_PORT`, `SCORECARD_DB_NAME`, `SCORECARD_DB_USER`, `SCORECARD_DB_PASSWORD` | — | The Scorecard database: new zap signers get their `user_id` there. The job refuses to start without them. |

`RESOLVER_IT=1 ./gradlew test` also runs `UserIdsIntegrationTest` against a real Neo4j and a
Postgres that already holds `nostr_user` (`RESOLVER_IT_NEO4J`, `RESOLVER_IT_NEO4J_PASSWORD`,
`RESOLVER_IT_PG`, `RESOLVER_IT_PG_USER`, `RESOLVER_IT_PG_PASSWORD`; defaults in the test).

CI builds `ghcr.io/nosfabrica/brainstorm_profile_resolver` on every push (branch, `sha-<short>`,
and `latest` on `main`). It runs as a nightly CronJob in
[brainstorm-k8s](https://github.com/NosFabrica/brainstorm-k8s).
