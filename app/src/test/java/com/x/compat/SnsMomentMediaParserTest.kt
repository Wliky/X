package com.x.compat

import org.junit.Assert.*
import org.junit.Test

class SnsMomentMediaParserTest {
    private class Media(val d: String, val e: Int = 2) {
        var paired: Media? = null
    }

    @Test fun `普通图片时间线逐项保留实况视频及静图顺序`() {
        val firstVideo = Media("video-a", 6)
        val lastVideo = Media("video-c", 6)
        val native = listOf(Media("image-a").apply { paired = firstVideo },
                Media("image-b"), Media("image-c").apply { paired = lastVideo })
        val parsed = native.map { SnsMomentMediaParser.parse(it, SnsSnapshot.IMAGE) }
        assertEquals(listOf("image-a", "image-b", "image-c"), parsed.map { it.id })
        assertEquals(listOf("video-a", null, "video-c"), parsed.map { it.liveVideo?.id })
        assertSame(firstVideo, parsed[0].liveVideo?.native)
        assertNull(parsed[1].liveVideo)
        assertSame(lastVideo, parsed[2].liveVideo?.native)
        val snapshot = SnsSnapshot("sns-id", "正文", SnsSnapshot.IMAGE, parsed)
        assertTrue(snapshot.isImage)
        assertTrue(snapshot.isLive)
        assertEquals(SnsSnapshot.IMAGE, snapshot.type)
    }

    @Test fun `原实况时间线继续保留单层图片视频配对`() {
        val image = Media("cover")
        val video = Media("video", 6)
        image.paired = video
        video.paired = image
        val parsed = SnsMomentMediaParser.parse(image, SnsSnapshot.LIVE_PHOTO)
        assertEquals("cover", parsed.id)
        assertEquals("video", parsed.liveVideo?.id)
        assertSame(video, parsed.liveVideo?.native)
        assertNull(parsed.liveVideo?.liveVideo)
    }

    @Test fun `普通图片关联字段本来为空时保持静图`() {
        val parsed = SnsMomentMediaParser.parse(Media("still"), SnsSnapshot.IMAGE)
        assertNull(parsed.liveVideo)
        assertFalse(SnsSnapshot("sns-id", "", SnsSnapshot.IMAGE, listOf(parsed)).isLive)
    }

    @Test fun `非空实况关联自引用或损坏时拒绝而非降级静图`() {
        val invalid = listOf(Media("self").apply { paired = this },
                Media("cover").apply { paired = Media("", 0) },
                Media("cover").apply { paired = Media("video", 0) },
                Media("cover").apply { paired = Media("", 6) })
        for (type in listOf(SnsSnapshot.IMAGE, SnsSnapshot.LIVE_PHOTO)) {
            for (image in invalid) {
                val result = runCatching { SnsMomentMediaParser.parse(image, type) }
                assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("不会降为普通图片"))
            }
        }
    }

    @Test fun `普通视频时间线不把同类子对象解释为实况`() {
        val video = Media("video", 6).apply { paired = Media("other", 6) }
        for (type in listOf(SnsSnapshot.VIDEO, SnsSnapshot.VIDEO_ALT, 3)) {
            assertNull(SnsMomentMediaParser.parse(video, type).liveVideo)
        }
    }

    private open class MediaBase {
        var pairFromBase: DerivedMedia? = null
    }
    private class DerivedMedia(val d: String, val e: Int = 2) : MediaBase()

    @Test fun `继承字段中的实况子项仍保持关联`() {
        val video = DerivedMedia("video", 6)
        val image = DerivedMedia("image").apply { pairFromBase = video }
        val parsed = SnsMomentMediaParser.parse(image, SnsSnapshot.IMAGE)
        assertEquals("video", parsed.liveVideo?.id)
        assertSame(video, parsed.liveVideo?.native)
    }
}
