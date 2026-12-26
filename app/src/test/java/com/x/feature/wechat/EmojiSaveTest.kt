package com.x.feature.wechat

import com.x.adapt.wechat.WeChatSymbols
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 表情源定位与解码的纯逻辑单测。 */
class EmojiSaveTest {

    private val md5 = "0123456789abcdef0123456789abcdef"

    /** 图片字段本身就是 md5 时直接采用。 */
    @Test
    fun takesMd5FromImgPath() {
        assertEquals(md5, EmojiSaveSupport.md5Of(md5.uppercase(), null))
    }

    /** 正文里的 md5 属性优先于散落片段。 */
    @Test
    fun takesMd5FromContentAttribute() {
        val content = "<msg><emoji md5=\"$md5\" type=\"1\"/><other a=\"ffffffffffffffffffffffffffffffff\"/></msg>"
        assertEquals(md5, EmojiSaveSupport.md5Of("emoji", content))
    }

    /** 正文里的 md5 标签也能取到。 */
    @Test
    fun takesMd5FromContentTag() {
        val content = "<msg><emoji><md5>$md5</md5></emoji></msg>"
        assertEquals(md5, EmojiSaveSupport.md5Of(null, content))
    }

    /** 路径里夹带的 md5 片段兜底采用。 */
    @Test
    fun takesMd5FromPathFragment() {
        assertEquals(md5, EmojiSaveSupport.md5Of("/sdcard/emoji/$md5.gif", null))
    }

    /** 没有任何 md5 时返回空串。 */
    @Test
    fun returnsEmptyWithoutMd5() {
        assertEquals("", EmojiSaveSupport.md5Of("emoji/x.gif", "<msg/>"))
        assertEquals("", EmojiSaveSupport.md5Of(null, null))
    }

    /** accPath 下四个候选位置按顺序给出。 */
    @Test
    fun buildsCandidatePaths() {
        val files = EmojiSaveSupport.candidates("/data/acc/", md5, "abc")
        assertEquals(4, files.size)
        assertEquals(listOf("acc", "abc", "decrypt", "emoji"), files.map { it.parentFile?.name })
        assertTrue(files.all { it.name == md5 })
    }

    /** 没有表情包编号时跳过分组目录。 */
    @Test
    fun skipsGroupDirectoryWithoutGroupId() {
        val files = EmojiSaveSupport.candidates("/data/acc/", md5, "")
        assertEquals(3, files.size)
        assertEquals(listOf("acc", "decrypt", "emoji"), files.map { it.parentFile?.name })
    }

    /** 缺少 accPath 或 md5 时不产生候选。 */
    @Test
    fun buildsNothingWithoutBase() {
        assertTrue(EmojiSaveSupport.candidates("", md5, "abc").isEmpty())
        assertTrue(EmojiSaveSupport.candidates("/data/acc/", "", "abc").isEmpty())
    }

    private interface IEmojiInfo
    private class EmojiInfo : IEmojiInfo
    private class DecoderShapes {
        fun legacy(info: EmojiInfo): ByteArray = ByteArray(0)
        fun offline(info: IEmojiInfo, save: Boolean): ByteArray = ByteArray(0)
        fun wrongParam(info: IEmojiInfo, count: Int): ByteArray = ByteArray(0)
        fun wrongReturn(info: IEmojiInfo, save: Boolean): Boolean = true
    }

    /** 新旧解密入口按形状识别，参数或返回类型不符的不算。 */
    @Test
    fun matchesDecoderEntryShapes() {
        val methods = DecoderShapes::class.java.declaredMethods.associateBy { it.name }
        assertTrue(WeChatSymbols.isEmojiDecoderMethod(methods.getValue("legacy")))
        assertTrue(WeChatSymbols.isEmojiDecoderMethod(methods.getValue("offline")))
        assertFalse(WeChatSymbols.isEmojiDecoderMethod(methods.getValue("wrongParam")))
        assertFalse(WeChatSymbols.isEmojiDecoderMethod(methods.getValue("wrongReturn")))
    }

    /** 解密失败时按字节头判断拿到的是什么。 */
    @Test
    fun printsHexHead() {
        assertEquals("47 49 46 38 39 61", EmojiSaveSupport.hexHead("GIF89a".toByteArray()))
        assertEquals("", EmojiSaveSupport.hexHead(null))
        assertEquals(
                "00 01 02 03 04 05 06 07",
                EmojiSaveSupport.hexHead(ByteArray(12) { it.toByte() })
        )
    }

    /** 常见图片格式按文件头给出扩展名。 */
    @Test
    fun detectsImageExtension() {
        assertEquals("gif", MediaSave.extOf("GIF89a".toByteArray()))
        assertEquals("png", MediaSave.extOf(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x00)))
        assertEquals("jpg", MediaSave.extOf(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())))
        assertEquals("bin", MediaSave.extOf(byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06)))
        assertTrue(MediaSave.isPlain("GIF89a".toByteArray()))
        assertFalse(MediaSave.isPlain(byteArrayOf(0x01, 0x02, 0x03)))
    }
}
