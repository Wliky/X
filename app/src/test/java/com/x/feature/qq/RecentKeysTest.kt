package com.x.feature.qq

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecentKeysTest {
    @Test
    fun `去重并限制容量`() {
        val keys = RecentKeys(2)
        assertTrue(keys.add("a"))
        assertFalse(keys.add("a"))
        assertTrue(keys.add("b"))
        assertFalse(keys.add("c"))
        assertFalse(keys.add("b"))
    }
}
