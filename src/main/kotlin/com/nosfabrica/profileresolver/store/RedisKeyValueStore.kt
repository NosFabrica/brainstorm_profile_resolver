package com.nosfabrica.profileresolver.store

import redis.clients.jedis.JedisPool
import java.security.MessageDigest

/**
 * Keys:
 * - `lnurl:<sha256(url)>` — HASH of an address's answer, so it is fetched once.
 * - `resolver_domain:<domain>` — HASH of a domain's failures and when to ask it again.
 * - `profile_resolver:cursor` — when the last complete pass started.
 * - `profile_resolver:full_pass` — HASH of an unfinished full pass (`started_at`, `after`).
 * - `profile_resolver:last_full_pass` — when the last finished full pass started.
 * - `profile_resolver:slice_pass` — HASH of unfinished slice passes, slot to `<day opened>:<last pubkey done>`.
 * - `profile_resolver:last_slice_pass` — HASH of slot to the epoch day its last slice pass finished.
 */
class RedisKeyValueStore(
    private val pool: JedisPool,
) : KeyValueStore,
    AutoCloseable {
    constructor(host: String, port: Int) : this(JedisPool(host, port))

    override fun close() = pool.close()

    override fun addressAnswer(url: String): AddressAnswer? =
        pool.resource.use { redis ->
            val h = redis.hgetAll(addressKey(url))
            val status = h["status"]?.let { s -> LnStatus.entries.firstOrNull { it.name == s } } ?: return null
            AddressAnswer(status, h["signer"], h["checked_at"]?.toLongOrNull() ?: 0)
        }

    override fun putAddressAnswer(
        url: String,
        answer: AddressAnswer,
    ) {
        pool.resource.use { redis ->
            val fields = mutableMapOf("url" to url, "status" to answer.status.name, "checked_at" to answer.checkedAt.toString())
            answer.signer?.let { fields["signer"] = it }
            val key = addressKey(url)
            redis.multi().apply {
                del(key)
                hset(key, fields)
                exec()
            }
        }
    }

    override fun domainHealth(domain: String): DomainHealth? =
        pool.resource.use { redis ->
            val h = redis.hgetAll(DOMAIN_PREFIX + domain)
            val failures = h["failures"]?.toIntOrNull() ?: return null
            DomainHealth(failures, h["retry_at"]?.toLongOrNull() ?: 0)
        }

    override fun putDomainHealth(
        domain: String,
        health: DomainHealth?,
    ) {
        pool.resource.use { redis ->
            if (health == null) {
                redis.del(DOMAIN_PREFIX + domain)
            } else {
                redis.hset(DOMAIN_PREFIX + domain, mapOf("failures" to health.failures.toString(), "retry_at" to health.retryAt.toString()))
            }
        }
    }

    override fun cursor(): Long? = pool.resource.use { it.get(CURSOR_KEY)?.toLongOrNull() }

    override fun putCursor(epochSeconds: Long) {
        pool.resource.use { it.set(CURSOR_KEY, epochSeconds.toString()) }
    }

    override fun fullPass(): FullPass? =
        pool.resource.use { redis ->
            val h = redis.hgetAll(FULL_PASS_KEY)
            val startedAt = h["started_at"]?.toLongOrNull() ?: return null
            FullPass(startedAt, h["after"] ?: "")
        }

    override fun putFullPass(pass: FullPass?) {
        pool.resource.use { redis ->
            if (pass == null) {
                redis.del(FULL_PASS_KEY)
            } else {
                redis.hset(FULL_PASS_KEY, mapOf("started_at" to pass.startedAt.toString(), "after" to pass.after))
            }
        }
    }

    override fun lastFullPassAt(): Long? = pool.resource.use { it.get(LAST_FULL_PASS_KEY)?.toLongOrNull() }

    override fun putLastFullPassAt(epochSeconds: Long) {
        pool.resource.use { it.set(LAST_FULL_PASS_KEY, epochSeconds.toString()) }
    }

    override fun slicePasses(): Map<Int, SlicePass> =
        pool.resource.use { redis ->
            redis.hgetAll(SLICE_PASS_KEY).mapNotNull { (k, v) -> k.toIntOrNull()?.let { it to slicePass(v) } }.toMap()
        }

    override fun putSlicePass(
        slot: Int,
        pass: SlicePass?,
    ) {
        pool.resource.use { redis ->
            if (pass == null) {
                redis.hdel(SLICE_PASS_KEY, slot.toString())
            } else {
                redis.hset(SLICE_PASS_KEY, slot.toString(), "${pass.openedOn}:${pass.after}")
            }
        }
    }

    override fun lastSlicePasses(): Map<Int, Long> =
        pool.resource.use { redis ->
            redis.hgetAll(LAST_SLICE_PASS_KEY).mapNotNull { (k, v) -> k.toIntOrNull()?.let { s -> v.toLongOrNull()?.let { s to it } } }.toMap()
        }

    override fun putLastSlicePass(
        slot: Int,
        epochDay: Long,
    ) {
        pool.resource.use { it.hset(LAST_SLICE_PASS_KEY, slot.toString(), epochDay.toString()) }
    }

    companion object {
        const val DOMAIN_PREFIX = "resolver_domain:"
        const val CURSOR_KEY = "profile_resolver:cursor"
        const val FULL_PASS_KEY = "profile_resolver:full_pass"
        const val LAST_FULL_PASS_KEY = "profile_resolver:last_full_pass"
        const val SLICE_PASS_KEY = "profile_resolver:slice_pass"
        const val LAST_SLICE_PASS_KEY = "profile_resolver:last_slice_pass"

        /** A value without a day predates it: treated as opened long ago, so it restarts. */
        fun slicePass(value: String) =
            if (':' in value) SlicePass(value.substringBefore(':').toLong(), value.substringAfter(':')) else SlicePass(Long.MIN_VALUE, value)

        /** A `lud06` URL can be long; its hash keeps the key small. */
        fun addressKey(url: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray())
            return "lnurl:" + digest.joinToString("") { "%02x".format(it) }
        }
    }
}
