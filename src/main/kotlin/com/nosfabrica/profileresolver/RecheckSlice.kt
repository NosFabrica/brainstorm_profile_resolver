package com.nosfabrica.profileresolver

/** Pubkeys from [from] (inclusive) up to [until] (exclusive); a null [until] has no upper bound. */
data class PubkeyRange(
    val from: String,
    val until: String?,
) {
    operator fun contains(pubkey: String) = pubkey >= from && (until == null || pubkey < until)
}

/**
 * Settled NIP-05s are re-checked one pubkey slice a night, the epoch day mod [DAYS], so each comes
 * round every [DAYS] days whenever it was last checked and the re-checks never bunch up.
 */
object RecheckSlice {
    const val DAYS = 30

    fun slotOf(epochDay: Long) = Math.floorMod(epochDay, DAYS.toLong()).toInt()

    fun of(epochDay: Long) = rangeOf(slotOf(epochDay))

    /** The latest night up to [epochDay] that is [slot]'s. */
    fun lastNight(
        slot: Int,
        epochDay: Long,
    ) = epochDay - Math.floorMod(epochDay - slot, DAYS.toLong())

    /** Bounds on the first four hex digits: a range lookup on the pubkey index. */
    fun rangeOf(slot: Int): PubkeyRange {
        require(slot in 0 until DAYS) { "slot $slot of $DAYS" }
        fun bound(i: Int) = "%04x".format(i * 65_536L / DAYS)
        return PubkeyRange(if (slot == 0) "" else bound(slot), if (slot == DAYS - 1) null else bound(slot + 1))
    }
}
