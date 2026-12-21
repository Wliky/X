package com.x.feature.wechat

import com.x.config.ConfigDocument
import com.x.config.XSettings
import com.x.feature.AvatarTime
import com.x.feature.MessageTimeStyle
import org.junit.Assert.*
import org.junit.Test

class ChatDisplayTest {
    @Test fun styleSnapshotReadsSettings() {
        val style = MessageTimeStyle.read(FakeConfig(mapOf(
                XSettings.KEY_TIME_POSITION to "above",
                XSettings.KEY_MESSAGE_TIME_PATTERN to " yyyy ",
                XSettings.KEY_MESSAGE_TIME_TEXT_SIZE to "12.5",
                XSettings.KEY_MESSAGE_TIME_MARGIN_H to "2",
                XSettings.KEY_MESSAGE_TIME_MARGIN_V to "3"
        )))
        assertTrue(style.above)
        assertEquals("yyyy", style.pattern)
        assertEquals(12.5f, style.textSize)
        assertEquals(2f, style.marginH)
        assertEquals(3f, style.marginV)
        val defaults = MessageTimeStyle.read(FakeConfig())
        assertFalse(defaults.above)
        assertEquals(XSettings.DEFAULT_MESSAGE_TIME_PATTERN, defaults.pattern)
        assertEquals(XSettings.DEFAULT_MESSAGE_TIME_TEXT_SIZE, defaults.textSize)
    }
    @Test fun zeroGapUsesVisibleGlyphEdges() {
        val below = AvatarTime.place(320, 140, 10, 20, 52, 62, 38, 3, 12, false, 0, 0, 10, 2, 0)
        assertEquals(62, below.y + 3)
        assertEquals(12, below.x)
        assertEquals(0, below.extra)
        val above = AvatarTime.place(320, 140, 268, 20, 310, 62, 38, 3, 12, true, 0, 0, 10, 2, 0)
        assertEquals(20, above.y + 12)
        assertEquals(270, above.x)
        assertEquals(0, above.extra)
    }

    @Test fun shortRowsKeepFullSizeAndSpacingDoesNotAccumulate() {
        for (above in listOf(true, false)) for (left in listOf(8, 272)) {
            val column = AvatarTime.columnWidth(320, left, left + 40)
            assertEquals(48, column)
            for (space in 0..80) for (inkHeight in 9..10) {
                fun position(extra: Int): AvatarTime.Placement {
                    val top = if (above) space + extra else 0
                    return AvatarTime.place(320, 40 + space + extra, left, top, left + 40, top + 40,
                            column, 3, 3 + inkHeight, above, 1, 500, 10, 2, extra)
                }
                val extra = position(0).extra
                val p = position(extra)
                assertEquals(extra, p.extra)
                assertEquals(maxOf(13, space), space + extra)
                assertEquals(if (above) space + extra - 1 - inkHeight else 41, p.y + 3)
                assertEquals(if (left == 8) 0 else left, p.x)
            }
        }
    }

    @Test fun wrappedTimeAndReusedLongRows() {
        val wrapped = AvatarTime.place(320, 40, 8, 0, 48, 40, 48, 2, 36, false, 0, 0, 34, 2, 0)
        assertEquals(36, wrapped.extra)
        val reused = AvatarTime.place(320, 180, 8, 0, 48, 40, 42, 2, 12, false, 0, 0, 10, 2, wrapped.extra)
        assertEquals(0, reused.extra)
        assertEquals(40, reused.y + 2)
    }

    @Test fun clearingMomentsSourceKeepsSwitchAndSurvivesBackup() {
        val preset = SourceLabel.presets.first()
        assertEquals(preset.encoded, SourceLabel.encodeInput(preset.id, preset.name))
        assertNull(SourceLabel.encodeInput(preset.id, ""))
        assertNull(SourceLabel.encodeInput("", preset.name))
        assertEquals("", SourceLabel.encodeInput("", ""))
        val cleared = requireNotNull(SourceLabel.encodeInput(" ", "  "))
        val values = mapOf(XSettings.KEY_MOMENTS_SOURCE_LABEL to cleared,
                WeChatFeatures.MOMENTS_SOURCE.configKey to true)
        val restored = ConfigDocument.decode(ConfigDocument.encode(values, "wechat"), "wechat")
        assertEquals(true, restored[WeChatFeatures.MOMENTS_SOURCE.configKey])
        assertEquals("", restored[XSettings.KEY_MOMENTS_SOURCE_LABEL])
        assertNull(SourceLabel.parse(restored[XSettings.KEY_MOMENTS_SOURCE_LABEL] as String))
    }

    @Test fun momentsSourceValidation() {
        for (item in SourceLabel.presets) assertEquals(item, SourceLabel.parse(item.encoded))
        assertNull(SourceLabel.parse("bad|name"))
        assertNull(SourceLabel.parse("wx00020f3788b9b216| "))
    }

    @Test fun backupSeparatesHosts() {
        val common = mapOf(XSettings.KEY_TIME_POSITION to "above")
        val values = common + mapOf(XSettings.KEY_MOMENTS_SOURCE_LABEL to SourceLabel.presets.first().encoded,
                XSettings.KEY_MESSAGE_TAIL_SOURCE_LABEL to SourceLabel.presets.last().encoded,
                XSettings.KEY_MOMENTS_SOURCE_RANDOM to true,
                XSettings.KEY_MESSAGE_TAIL_SOURCE_RANDOM to true,
                WeChatFeatures.MOMENTS_SOURCE.configKey to true)
        assertEquals(values, ConfigDocument.decode(ConfigDocument.encode(values, "wechat"), "wechat"))
        assertEquals(common, ConfigDocument.decode(ConfigDocument.encode(values, "qq"), "qq"))
    }
}
