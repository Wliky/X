package com.x.compat.qq

import com.tencent.qqnt.kernel.nativeinterface.MsgElement
import com.tencent.qqnt.kernel.nativeinterface.PicElement
import com.tencent.qqnt.kernel.nativeinterface.TextElement
import com.tencent.qqnt.kernel.nativeinterface.VideoCodecFormatType
import com.tencent.qqnt.kernel.nativeinterface.VideoElement
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class QqElementSnapshotTest {
    private val loader = javaClass.classLoader!!

    private fun video() = MsgElement().apply {
        elementType = 5
        ext = null
        videoElement = VideoElement().apply {
            filePath = "/video/original.mp4"
            fileUuid = "video-uuid"
            fileSize = 8_000_000_001L
            thumbPath = hashMapOf(0 to "/thumb/small.jpg", 720 to "/thumb/large.jpg")
            importRichMediaContext = byteArrayOf(0, 1, -1, 127)
            sourceVideoCodecFormat = VideoCodecFormatType.H265
        }
    }

    private fun roundTrip(elements: List<Any?>): List<Any?> {
        val json = QqAccess.snapshotElements(elements)!!
        assertFalse(QqAccess.snapshotPartial(json))
        return QqAccess.rebuildElements(loader, JSONObject(json.toString()))!!
    }

    @Test fun `视频落盘再重建保留整数缩略图键与视频字段`() {
        val original = video()
        val restored = roundTrip(listOf(original)).single() as MsgElement
        assertNotSame(original, restored)
        assertEquals(5, restored.elementType)
        assertNull(restored.ext)
        val media = restored.videoElement!!
        assertEquals("/video/original.mp4", media.filePath)
        assertEquals("video-uuid", media.fileUuid)
        assertEquals(8_000_000_001L, media.fileSize)
        assertEquals("/thumb/large.jpg", media.thumbPath!![720])
        assertTrue((media.thumbPath as Map<*, *>).keys.all { it is Int })
        assertArrayEquals(byteArrayOf(0, 1, -1, 127), media.importRichMediaContext)
        assertEquals(VideoCodecFormatType.H265, media.sourceVideoCodecFormat)
    }

    @Test fun `多元素保留顺序及同一元素上的文本`() {
        val media = video().apply { textElement = TextElement().apply { content = "视频说明" } }
        val text = MsgElement().apply { elementType = 1; textElement = TextElement().apply { content = "第二段" } }
        val restored = roundTrip(listOf(media, text)).map { it as MsgElement }
        assertEquals(2, restored.size)
        assertEquals("视频说明", restored[0].textElement!!.content)
        assertNotNull(restored[0].videoElement)
        assertEquals("第二段", restored[1].textElement!!.content)
        assertFalse(QqAccess.isPlainText(listOf(media)))
    }

    @Test fun `映射中不同键类型与空值不混淆`() {
        val media = video().apply {
            videoElement!!.metadata = hashMapOf(1 to "int", 1L to "long", "1" to "string", null to null)
        }
        val result = (roundTrip(listOf(media)).single() as MsgElement).videoElement!!.metadata!!
        assertEquals(4, result.size)
        assertEquals("int", result[1])
        assertEquals("long", result[1L])
        assertEquals("string", result["1"])
        assertTrue(result.containsKey(null))
        assertNull(result[null])
    }

    @Test fun `快照独立于宿主后续原地改写`() {
        val media = video()
        val json = QqAccess.snapshotElements(listOf(media))!!
        media.videoElement!!.thumbPath!!.clear()
        media.videoElement!!.filePath = ""
        val restored = QqAccess.rebuildElements(loader, JSONObject(json.toString()))!!.single() as MsgElement
        assertEquals("/video/original.mp4", restored.videoElement!!.filePath)
        assertEquals(2, restored.videoElement!!.thumbPath!!.size)
    }

    @Test fun `损坏字段拒绝重建半成品`() {
        val shot = QqAccess.snapshotElement(video())!!
        shot.getJSONObject("r").getJSONObject("videoElement").put("fileSize", "bad")
        assertNull(QqAccess.rebuildElement(loader, shot))
    }

    @Test fun `缺失字段或旧版快照拒绝重建`() {
        val shot = QqAccess.snapshotElement(video())!!
        shot.getJSONObject("r").getJSONObject("videoElement").remove("fileUuid")
        assertNull(QqAccess.rebuildElement(loader, shot))
        val old = JSONObject().put("g", 2).put("u", "")
        assertTrue(QqAccess.snapshotPartial(old))
        assertNull(QqAccess.rebuildElement(loader, old))
    }

    @Test fun `宿主新增的引用字段在旧快照里按默认值还原`() {
        val shot = QqAccess.snapshotElement(video())!!
        shot.getJSONObject("r").remove("dmFeedCardElement")
        val restored = QqAccess.rebuildElement(loader, shot) as MsgElement
        assertNull(restored.dmFeedCardElement)
        assertEquals(5, restored.elementType)
        assertEquals("/video/original.mp4", restored.videoElement!!.filePath)
    }

    @Test fun `宿主新增的嵌套引用字段同样兼容旧快照`() {
        val shot = QqAccess.snapshotElement(MsgElement().apply {
            elementType = 2
            picElement = PicElement()
        })!!
        shot.getJSONObject("r").remove("dmFeedCardElement")
        val restored = QqAccess.rebuildElement(loader, shot) as MsgElement
        assertNull(restored.dmFeedCardElement)
        assertNotNull(restored.picElement)
    }

    @Test fun `任一元素残缺则整条消息不还原`() {
        val shot = QqAccess.snapshotElements(listOf(video(), video()))!!
        shot.getJSONArray("a").getJSONObject(1).put("u", "thumbPath")
        assertTrue(QqAccess.snapshotPartial(shot))
        assertNull(QqAccess.rebuildElements(loader, shot))
    }

    @Test fun `不支持的映射值标记残缺`() {
        val media = video().apply { videoElement!!.metadata = hashMapOf("unknown" to Any()) }
        val shot = QqAccess.snapshotElements(listOf(media))!!
        assertTrue(QqAccess.snapshotPartial(shot))
        assertNull(QqAccess.rebuildElements(loader, shot))
    }

    @Test fun `动画表情与普通图片的撤回提示分别识别`() {
        fun preview(pic: PicElement) = QqAccess.textOfElements(listOf(MsgElement().apply { picElement = pic }))
        assertEquals("[动画表情]", preview(PicElement().apply { picSubType = 1 }))
        assertEquals("[动画表情]", preview(PicElement().apply { emojiWebUrl = "https://emoji.invalid/1" }))
        assertEquals("[动画表情]", preview(PicElement().apply { summary = "[动画表情]" }))
        assertEquals("[图片]", preview(PicElement()))
        assertEquals("[动画表情]", QqAccess.textOfElements(listOf(MsgElement().apply { giphyElement = "gif" })))
    }
}
