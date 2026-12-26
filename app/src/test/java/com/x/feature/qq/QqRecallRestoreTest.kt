package com.x.feature.qq

import com.tencent.qqnt.kernel.nativeinterface.GrayTipElement
import com.tencent.qqnt.kernel.nativeinterface.MsgElement
import com.tencent.qqnt.kernel.nativeinterface.MsgRecord
import com.tencent.qqnt.kernel.nativeinterface.PicElement
import com.tencent.qqnt.kernel.nativeinterface.TextElement
import com.tencent.qqnt.kernel.nativeinterface.VideoElement
import com.x.compat.qq.QqAccess
import com.x.core.XLog
import com.x.diagnostics.MemoryPreferences
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class QqRecallRestoreTest {
    private val loader = javaClass.classLoader!!
    private val prefs = MemoryPreferences()
    private lateinit var feature: QqAntiRecallFeature
    private val peer = "u_peer_test"
    private val uid = "u_recall_test"

    @Before fun prepare() {
        feature = QqAntiRecallFeature()
        QqAntiRecallFeature::class.java.getDeclaredField("archive").apply { isAccessible = true }
                .set(feature, prefs)
        clearCaches()
    }

    @After fun cleanup() {
        clearCaches()
        XLog.install { _, _, _, _ -> }
    }

    private fun clearCaches() {
        for (name in listOf("CACHE", "BY_SEQ")) cache(name).clear()
    }

    private fun capture(): MutableList<String> {
        val messages = arrayListOf<String>()
        XLog.setLevel(XLog.Level.INFO)
        XLog.install { _, _, message, _ -> messages.add(message) }
        return messages
    }

    @Suppress("UNCHECKED_CAST")
    private fun cache(name: String): MutableMap<Any, Any> =
            QqAntiRecallFeature::class.java.getDeclaredField(name).apply { isAccessible = true }
                    .get(null) as MutableMap<Any, Any>

    private fun invoke(name: String, vararg args: Any): Any? =
            QqAntiRecallFeature::class.java.declaredMethods.single {
                it.name == name && it.parameterCount == args.size
            }.apply { isAccessible = true }.invoke(feature, *args)

    private fun record(id: Long = 421, seq: Long = 421, otherPeer: String = peer) = MsgRecord().apply {
        msgId = id
        msgSeq = seq
        peerUid = otherPeer
        msgType = 5
        subMsgType = 4
        elements.add(MsgElement().apply {
            elementType = 8
            grayTipElement = GrayTipElement().apply { revokeElement = "revoke" }
        })
    }

    private fun text(value: String, id: Long = 421) = record(id).apply {
        msgType = 2
        subMsgType = 1
        elements.clear()
        elements.add(MsgElement().apply {
            elementType = 1
            textElement = TextElement().apply { content = value }
        })
    }

    private fun archive(value: String, type: Int = 2, sub: Int = 1, owner: String = uid) {
        val json = JSONObject().put("p", peer).put("c", 1).put("y", type).put("z", sub)
                .put("x", value).put("s", "u_sender_test").put("n", "测试")
                .put("t", 1796033355L).put("q", 421)
        prefs.edit().putString("$owner:p${peer.hashCode()}:s421", json.toString()).commit()
    }

    private fun repair(record: MsgRecord): Boolean =
            invoke("repair", loader, record, "test") as Boolean

    private fun update(record: MsgRecord): Boolean =
            invoke("repair", loader, record, "update") as Boolean

    private fun archiveMedia(element: MsgElement, type: Int, sub: Int) {
        archive("", type, sub)
        val key = "$uid:p${peer.hashCode()}:s421"
        val json = JSONObject(prefs.getString(key, null)!!)
                .put("e", QqAccess.snapshotElements(listOf(element))!!.toString())
        prefs.edit().putString(key, json.toString()).commit()
    }

    @Suppress("UNCHECKED_CAST")
    private fun tip(): MsgRecord = record(id = 422).apply {
        subMsgType = 17
        elements.single().grayTipElement!!.revokeElement = null
        val ids = QqAntiRecallFeature::class.java.getDeclaredField("tipIds").apply { isAccessible = true }
                .get(feature) as MutableSet<Long>
        ids.add(msgId)
    }

    @Test fun `普通文字按真实2和1类型缓存并持久化`() {
        val original = text("原文\n第二行")
        invoke("remember", loader, original)
        val cached = cache("CACHE")[original.msgId]
        assertNotNull(cached)
        invoke("stash", loader, cached!!, original.msgId, original.msgSeq, uid)
        val saved = JSONObject(prefs.all.values.single() as String)
        assertEquals("原文\n第二行", saved.getString("x"))
        assertEquals(2, saved.getInt("y"))
        assertEquals(1, saved.getInt("z"))
    }

    @Test fun `已有文字存档冷启动恢复正文与真实类型`() {
        archive("已存档的原文")
        val gray = record()
        assertTrue(repair(gray))
        assertEquals("已存档的原文", QqAccess.textOfElements(gray.elements))
        assertEquals(2L, gray.msgType)
        assertEquals(1L, gray.subMsgType)
    }

    @Test fun `正文恰好是视频占位字样的正常文字仍可恢复`() {
        archive("[视频]")
        val gray = record()
        assertTrue(repair(gray))
        assertEquals("[视频]", QqAccess.textOfElements(gray.elements))
    }

    @Test fun `媒体记录只剩占位文字仍不缓存`() {
        val placeholder = text("[视频]").apply { msgType = 7; subMsgType = 0 }
        invoke("remember", loader, placeholder)
        assertTrue(cache("CACHE").isEmpty())
    }

    @Test fun `没有元素快照的媒体存档不恢复成假文字`() {
        archive("[视频]", 7, 0)
        val gray = record()
        assertFalse(repair(gray))
        assertEquals(5L, gray.msgType)
    }

    @Test fun `提示排在原消息前也在首次成项恢复`() {
        archive("原文")
        val gray = record()
        val ownTip = tip()
        val list = arrayListOf(ownTip, gray)
        invoke("repairBeforeTransform", loader, list)
        assertTrue(list.contains(gray))
        assertEquals("原文", QqAccess.textOfElements(gray.elements))
        assertEquals(17L, ownTip.subMsgType)
    }

    @Test fun `原消息排在提示前也保持相同恢复结果`() {
        archive("原文")
        val gray = record()
        val list = arrayListOf(gray, tip())
        invoke("repairBeforeTransform", loader, list)
        assertEquals("原文", QqAccess.textOfElements(gray.elements))
        assertEquals(2, list.size)
    }

    @Test fun `没有可还原原文时不因已有模块提示隐藏原灰条`() {
        val gray = record()
        val list = arrayListOf(tip(), gray)
        invoke("dropExtraTips", loader, list)
        assertTrue(list.contains(gray))
    }

    @Test fun `不同会话相同序号不交叉删除`() {
        val other = record(id = 423, otherPeer = "u_other_peer")
        val list = arrayListOf(tip(), text("本会话原文"), other)
        invoke("dropExtraTips", loader, list)
        assertTrue(list.contains(other))
    }

    @Test fun `完整原文与模块提示都在时才移除额外灰条`() {
        val extra = record(id = 424)
        val original = text("原文")
        val ownTip = tip()
        val list = arrayListOf(ownTip, extra, original)
        invoke("dropExtraTips", loader, list)
        assertEquals(listOf(ownTip, original), list)
    }

    @Test fun `多次重新加载不因先前处理过同序号而跳过`() {
        archive("原文")
        repeat(8) {
            val gray = record()
            invoke("repairBeforeTransform", loader, arrayListOf(tip(), gray))
            assertEquals("原文", QqAccess.textOfElements(gray.elements))
        }
    }

    @Test fun `宿主原地改写文字元素后仍按独立正文存档恢复`() {
        val original = text("独立保留的原文")
        invoke("remember", loader, original)
        val cached = cache("CACHE")[original.msgId]
        assertNotNull(cached)
        original.elements.single().apply {
            textElement = null
            grayTipElement = GrayTipElement().apply { revokeElement = "revoke" }
        }
        invoke("stash", loader, cached!!, original.msgId, original.msgSeq, uid)
        clearCaches()
        val gray = record()
        assertTrue(repair(gray))
        assertEquals("独立保留的原文", QqAccess.textOfElements(gray.elements))
    }

    @Test fun `其他账号文字存档不能用于当前账号`() {
        archive("其他账号原文", owner = "u_other_account")
        assertFalse(repair(record()))
    }

    @Test fun `冷启动图片在三十次撤回刷新中持续恢复`() {
        archiveMedia(MsgElement().apply {
            elementType = 2
            picElement = PicElement()
        }, 2, 2)
        repeat(30) { index ->
            val incoming = record(id = 428)
            assertTrue("图片第 ${index + 1} 次刷新", update(incoming))
            assertEquals(2L, incoming.msgType)
            assertEquals(2L, incoming.subMsgType)
            assertNotNull(incoming.elements.single().picElement)
        }
    }

    @Test fun `冷启动视频在三十次撤回刷新中持续恢复`() {
        archiveMedia(MsgElement().apply {
            elementType = 5
            videoElement = VideoElement().apply { filePath = "/video/test.mp4" }
        }, 7, 0)
        repeat(30) { index ->
            val incoming = record(id = 429)
            assertTrue("视频第 ${index + 1} 次刷新", update(incoming))
            assertEquals(7L, incoming.msgType)
            assertEquals(0L, incoming.subMsgType)
            assertEquals("/video/test.mp4", incoming.elements.single().videoElement!!.filePath)
        }
    }

    @Test fun `缓存媒体被宿主在同一对象上反复改回灰条仍恢复`() {
        val original = record(id = 431).apply {
            msgType = 7
            subMsgType = 0
            elements = arrayListOf(MsgElement().apply {
                elementType = 5
                videoElement = VideoElement().apply { filePath = "/video/cached.mp4" }
            })
        }
        invoke("remember", loader, original)
        repeat(30) { index ->
            original.msgType = 5
            original.subMsgType = 4
            original.elements = record().elements
            assertTrue("同一对象第 ${index + 1} 次覆盖", update(original))
            assertEquals(7L, original.msgType)
            assertEquals("/video/cached.mp4", original.elements.single().videoElement!!.filePath)
        }
    }

    @Test fun `存档视频每次恢复与先前交给宿主的元素隔离`() {
        archiveMedia(MsgElement().apply {
            elementType = 5
            videoElement = VideoElement().apply { filePath = "/video/archived.mp4" }
        }, 7, 0)
        val first = record()
        assertTrue(repair(first))
        val previous = first.elements.single().videoElement!!
        previous.filePath = "overwritten"
        val next = record()
        assertTrue(repair(next))
        assertEquals("/video/archived.mp4", next.elements.single().videoElement!!.filePath)
        assertNotSame(previous, next.elements.single().videoElement)
    }

    @Test fun `内存媒体恢复后被原地改写仍使用独立快照`() {
        val incoming = record().apply {
            msgType = 7
            subMsgType = 0
            elements = arrayListOf(MsgElement().apply {
                elementType = 5
                videoElement = VideoElement().apply { filePath = "/video/memory.mp4" }
            })
        }
        invoke("remember", loader, incoming)
        repeat(3) {
            incoming.msgType = 5
            incoming.subMsgType = 4
            incoming.elements = record().elements
            assertTrue(repair(incoming))
            assertEquals("/video/memory.mp4", incoming.elements.single().videoElement!!.filePath)
            incoming.elements.single().videoElement!!.filePath = "overwritten"
        }
    }

    @Test fun `残缺媒体快照保留原生灰条`() {
        archiveMedia(MsgElement().apply {
            elementType = 5
            videoElement = VideoElement()
        }, 7, 0)
        val key = "$uid:p${peer.hashCode()}:s421"
        val saved = JSONObject(prefs.getString(key, null)!!)
        val shot = JSONObject(saved.getString("e"))
        shot.getJSONArray("a").getJSONObject(0).put("u", "videoElement")
        prefs.edit().putString(key, saved.put("e", shot.toString()).toString()).commit()
        val incoming = record()
        val original = incoming.elements
        assertFalse(repair(incoming))
        assertSame(original, incoming.elements)
        assertEquals(5L, incoming.msgType)
        assertEquals(4L, incoming.subMsgType)
    }

    @Test fun `正常消息不会被同坐标旧存档覆盖`() {
        archive("旧存档")
        val incoming = text("当前正文")
        assertFalse(repair(incoming))
        assertEquals("当前正文", QqAccess.textOfElements(incoming.elements))
    }

    @Test fun `同会话坐标不同聊天类型不能交叉还原`() {
        archive("单聊存档")
        assertFalse(repair(record().apply { chatType = 2 }))
        invoke("remember", loader, text("单聊缓存"))
        assertFalse(repair(record().apply { chatType = 2 }))
    }

    @Test fun `历史灰条没有原文缓存时保持原样且不写警告`() {
        val messages = capture()
        repeat(30) { assertFalse(update(record(id = 900, seq = 900))) }
        assertTrue(messages.none { it.contains("灰条") })
    }

    @Test fun `存档只有占位文本时保持原样且不写警告`() {
        archive("[视频]", 7, 0)
        val messages = capture()
        repeat(5) { assertFalse(update(record(id = 901, seq = 901))) }
        assertTrue(messages.none { it.contains("灰条") || it.contains("占位") })
    }
}
