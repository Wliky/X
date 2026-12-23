package com.x.config

import com.x.diagnostics.MemoryPreferences
import org.junit.Assert.*
import org.junit.Test

class SnsFakeLikeCountTest {
    @Test fun `随机点赞包含百人档且默认人数保持可用`() {
        assertArrayEquals(intArrayOf(10, 20, 50, 100), XSettings.SNS_FAKE_LIKE_COUNTS)
        assertEquals(10, XSettings.snsFakeLikeCount(null))
        val prefs = MemoryPreferences()
        prefs.edit().putString(XSettings.KEY_SNS_FAKE_LIKE_COUNT, "100").commit()
        assertEquals(100, XSettings.snsFakeLikeCount(prefs))
        prefs.edit().putString(XSettings.KEY_SNS_FAKE_LIKE_COUNT, "90").commit()
        assertEquals(100, XSettings.snsFakeLikeCount(prefs))
        prefs.edit().putString(XSettings.KEY_SNS_FAKE_LIKE_COUNT, "9999").commit()
        assertEquals(100, XSettings.snsFakeLikeCount(prefs))
        prefs.edit().putString(XSettings.KEY_SNS_FAKE_LIKE_COUNT, "invalid").commit()
        assertEquals(10, XSettings.snsFakeLikeCount(prefs))
    }
}
