package com.nosfabrica.profileresolver.store

import kotlin.test.Test
import kotlin.test.assertEquals

class SlicePassValueTest {
    @Test
    fun readsTheDayAndThePubkey() {
        assertEquals(SlicePass(20_500, "ab".repeat(32)), RedisKeyValueStore.slicePass("20500:" + "ab".repeat(32)))
        assertEquals(SlicePass(20_500, ""), RedisKeyValueStore.slicePass("20500:"))
    }

    @Test
    fun aValueWithoutADayRestarts() {
        assertEquals(SlicePass(Long.MIN_VALUE, "ab".repeat(32)), RedisKeyValueStore.slicePass("ab".repeat(32)))
    }
}
