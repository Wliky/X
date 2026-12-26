package com.x.ai

import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneId

class AiSummaryReportTest {
    @Test fun `群总结素材按宿主名字标注并统计实际文字和小时`() {
        val calls = ArrayList<Pair<String, String?>>()
        val stats = AiSummaryCollector("self", "group@chatroom", { id, group -> calls.add(id to group); if (id == "alice") "群昵称" else "备注" }, ZoneId.of("UTC"))
        val at = 1_800_000_000_000L
        assertTrue(stats.add(AiMessage(1, at, false, "alice:\n下周一见"))!!.endsWith("群昵称：下周一见"))
        stats.add(AiMessage(2, at, false, "alice:\n确认"))
        stats.add(AiMessage(3, at, true, "好的"))
        stats.add(AiMessage(4, at, false, "没有发送者前缀的文字"))
        assertNull(stats.add(AiMessage(5, at, false, " \n")))
        val result = stats.snapshot()
        assertEquals(4L, result.messages)
        assertEquals(2, result.participants)
        assertEquals(1L, result.unknownSenders)
        assertEquals(4L, result.hours.sum())
        assertEquals(listOf(AiSummaryMember("群昵称", 2), AiSummaryMember("备注", 1)), result.members)
        assertEquals(listOf("alice" to "group@chatroom", "self" to "group@chatroom"), calls)
    }

    @Test fun `私聊正文冒号换行保持原文且自己不算对方`() {
        val stats = AiSummaryCollector("self", "friend", { _, group -> assertNull(group); "朋友 备注" })
        val text = "计划：\n一、出发\n二、集合"
        assertTrue(stats.add(AiMessage(1, 1_800_000_000_000L, false, text))!!.endsWith("朋友 备注：$text"))
        assertEquals(1, stats.snapshot().participants)
    }

    @Test fun `总结分区保留空标题段和不同格式标题`() {
        val result = AiSummarySections.parse("开场\n\n【话题】\n正文\n【空章节】\n## 后续\n下一步")
        assertEquals(listOf("内容概览", "话题", "空章节", "后续"), result.map { it.title })
        assertEquals(listOf("开场", "正文", "", "下一步"), result.map { it.body })
    }

    @Test fun `超长正文按展示块排版不截断也不拆坏表情`() {
        val text = "长正文😀".repeat(5000)
        val section = AiSummarySection("详情", text)
        val blocks = AiSummarySections.blocks(section)
        assertTrue(blocks.size > 2)
        assertEquals(text, blocks.joinToString("") { it.body })
        assertTrue(blocks.all { !it.body.first().isLowSurrogate() && !it.body.last().isHighSurrogate() })
    }

    @Test fun `文字图片与发送文档包含同一份完整正文和统计`() {
        val body = "【主要话题】\n真实约定😀\n\n**后续**\n" + "保留内容。".repeat(1200)
        val stats = AiSummaryStats(12, 2, 1, List(24) { if (it == 9) 12L else 0L }, listOf(AiSummaryMember("好友备注", 7)))
        val document = AiSummaryReport("会话", null, body, stats).document()
        val plain = document.plainText()
        assertTrue(plain.startsWith("会话 · 聊天总结"))
        assertTrue(!plain.contains("智能摘要"))
        assertTrue(plain.contains("消息总数 12 条"))
        assertTrue(plain.contains("09时 12 条"))
        assertTrue(plain.contains("好友备注 · 7 条"))
        assertEquals("真实约定😀", document.sections.first { it.title == "主要话题" }.body)
        assertEquals("保留内容。".repeat(1200), document.sections.last().body)
        assertEquals("后续", document.sections.last().title)
        assertTrue(plain.endsWith(document.sections.last().body))
    }

    @Test fun `多媒体归类互斥并排除系统提示和嵌套引用重复计数`() {
        val collector = AiSummaryCollector("self", "g@chatroom", { id, _ -> if (id == "a") "同名" else "同名" })
        val types = listOf(1, 3, 43, 34, 47, 0x1a000031, 49, 49, 10000)
        val content = listOf("a:\n文字😀", "a:\n<img/>", "b:\n<videomsg/>", "b:\n<voicemsg/>", "a:\n<emoji/>",
                "a:\n<appmsg><type>2001</type></appmsg>", "b:\n<appmsg><type>2000</type></appmsg>",
                "a:\n<appmsg><type>57</type><title>已确认</title><refermsg><type>1</type><content>明天十点</content></refermsg></appmsg>", "通知")
        val lines = types.mapIndexedNotNull { index, type -> collector.add(AiMessage(index.toLong() + 1, 1_800_000_000_000L, false, content[index], type)) }
        val stats = collector.snapshot()
        assertEquals(8L, stats.messages)
        assertEquals(8L, stats.kinds.values.sum())
        assertEquals(8L, stats.hours.sum())
        assertEquals(2, stats.participants)
        assertEquals(2, stats.members.size)
        assertEquals(1L, stats.kinds[AiMessageKind.RED_PACKET])
        assertEquals(1L, stats.kinds[AiMessageKind.TRANSFER])
        assertEquals(2, lines.size)
        assertTrue(lines.last().contains("已确认") && lines.last().contains("明天十点"))
    }

    @Test fun `文件链接和小程序卡片按可读文字上传而其余媒体只统计`() {
        val collector = AiSummaryCollector("self", "g@chatroom", { _, _ -> "某人" }, ZoneId.of("UTC"))
        val at = 1_800_000_000_000L
        val file = collector.add(AiMessage(1, at, false, "a:\n<appmsg><type>6</type><title>报告.pdf</title></appmsg>", 49))
        val link = collector.add(AiMessage(2, at, false, "a:\n<appmsg><type>5</type><title>文章标题</title><url>https://example.com</url></appmsg>", 49))
        val mini = collector.add(AiMessage(3, at, false, "a:\n<appmsg><type>33</type><title>小程序</title></appmsg>", 49))
        assertNull(collector.add(AiMessage(4, at, false, "a:\n<img md5=\"x\"/>", 3)))
        assertTrue(file!!.contains("报告.pdf"))
        assertTrue(link!!.contains("文章标题") && link.contains("https://example.com"))
        assertTrue(mini!!.contains("小程序"))
        val stats = collector.snapshot()
        assertEquals(4L, stats.messages)
        assertEquals(1L, stats.kinds[AiMessageKind.FILE])
        assertEquals(1L, stats.kinds[AiMessageKind.LINK])
        assertEquals(1L, stats.kinds[AiMessageKind.MINI_PROGRAM])
        assertEquals(1L, stats.kinds[AiMessageKind.IMAGE])
        assertEquals(null, stats.kinds[AiMessageKind.TEXT])
    }

    @Test fun `微信通话记录单独统计且不作为可读总结正文`() {
        val collector = AiSummaryCollector("self", "friend", { _, _ -> "" }, ZoneId.of("UTC"))
        val call = AiMessage(1, 1_800_000_000_000L, false, "<voipmsg />", type = 0x1a000032)
        assertEquals(AiMessageKind.CALL, AiMessageContent.kind(call))
        assertNull(collector.add(call))
        val unknown = call.copy(id = 2, text = "<unknown />", type = 77)
        assertEquals(AiMessageKind.OTHER, AiMessageContent.kind(unknown))
        assertNull(collector.add(unknown))
        val stats = collector.snapshot()
        assertEquals(2L, stats.messages)
        assertEquals(1L, stats.kinds[AiMessageKind.CALL])
        assertEquals(1L, stats.kinds[AiMessageKind.OTHER])
        assertTrue(stats.types().contains("通话" to 1L))
    }

    @Test fun `默认总结要求写出的成品能被海报完整取到`() {
        val prompt = AiText.DEFAULT_SUMMARY_PROMPT
        listOf("【核心摘要】", "【主要话题】", "【重要事项】", "【精彩观点】", "已达成的共识：", "分歧与待确认：").forEach {
            assertTrue("默认要求缺少 $it", prompt.contains(it))
        }
        val text = "大家把周六的站会挪到了下午三点。\n" +
                "【核心摘要】\n站会改到周六 15:00，地点仍在三楼会议室。\n会前需要有人提前半小时开门。\n" +
                "【主要话题】\n站会时间调整 约 6 条消息：改到周六下午三点，地点不变\n会议室安排 约 3 条消息：确认三楼会议室\n" +
                "【重要事项】\n已达成的共识：站会改到周六 15:00。\n待办与后续：王五提前半小时开门。\n分歧与待确认：线上参会是否开麦。\n" +
                "【精彩观点】\n下午三点大家都方便（张三）\n别再改时间了（李四）"
        val digest = AiSummaryDigest.of(AiSummaryReport("会话", null, text, null).document())
        assertEquals("大家把周六的站会挪到了下午三点。", digest.headline)
        assertEquals(2, digest.keys.size)
        assertEquals(listOf("站会时间调整", "会议室安排"), digest.topics.map { it.name })
        assertEquals(6, digest.topics.first().count)
        assertEquals(listOf("改到周六下午三点，地点不变", "确认三楼会议室"), digest.topics.map { it.summary })
        assertEquals(listOf("已达成的共识", "待办与后续", "分歧与待确认"), digest.facts.map { it.title })
        assertEquals(listOf("张三", "李四"), digest.quotes.map { it.speaker })
        assertEquals("下午三点大家都方便", digest.quotes.first().text)
    }

    @Test fun `默认要求不允许省略整段`() {
        val prompt = AiText.DEFAULT_SUMMARY_PROMPT
        listOf("四段都要出现", "不省略段标题", "本时段没有待办", "话题名 约 N 条消息：一句话概括").forEach {
            assertTrue("默认要求缺少 $it", prompt.contains(it))
        }
        assertFalse("默认要求不应允许省略整段", prompt.contains("整段没有内容的直接省略"))
    }

    @Test fun `带序号的段标题也能分段`() {
        val text = "1. 【核心摘要】\n站会改到周六 15:00。\n2. 【主要话题】\n站会时间调整 约 6 条消息"
        val digest = AiSummaryDigest.of(AiSummaryReport("会话", null, text, null).document())
        assertEquals(listOf("站会改到周六 15:00。"), digest.keys)
        assertEquals(listOf("站会时间调整"), digest.topics.map { it.name })
    }

    @Test fun `话题旧格式无概括时仍解析名称和条数`() {
        val text = "【主要话题】\n站会时间调整 约 6 条消息"
        val digest = AiSummaryDigest.of(AiSummaryReport("会话", null, text, null).document())
        assertEquals(listOf("站会时间调整"), digest.topics.map { it.name })
        assertEquals("", digest.topics.single().summary)
        assertEquals(6, digest.topics.single().count)
    }

    @Test fun `文字里的支付XML和表情符号不改变消息类型`() {
        val message = AiMessage(1, 1, false, "<appmsg><type>2001</type></appmsg>😀")
        assertEquals(AiMessageKind.TEXT, AiMessageContent.kind(message))
        assertEquals(AiMessageKind.VIDEO, AiMessageContent.kind(message.copy(type = 62)))
    }

    @Test fun `本地统计摘要包含每人各类型条数`() {
        val collector = AiSummaryCollector("self", "g@chatroom",
                { id, _ -> if (id == "alice") "群昵称" else "备注" }, ZoneId.of("UTC"))
        val at = 1_800_000_000_000L
        collector.add(AiMessage(1, at, false, "alice:\n你好", 1))
        collector.add(AiMessage(2, at, false, "alice:\n<videomsg/>", 43))
        collector.add(AiMessage(3, at, false, "alice:\n<videomsg/>", 43))
        collector.add(AiMessage(4, at, false, "bob:\n<msg/>", 3))
        val digest = collector.promptDigest()
        assertTrue(digest.contains("消息总数 4 条"))
        assertTrue(digest.contains("群昵称：共 3 条（文字 1 条、视频 2 条）"))
        assertTrue(digest.contains("备注：共 1 条（图片 1 条）"))
    }

    @Test fun `位置名片音乐与视频各自归类`() {
        val at = 1_800_000_000_000L
        assertEquals(AiMessageKind.LOCATION, AiMessageContent.kind(AiMessage(1, at, false, "<msg />", 48)))
        assertEquals(AiMessageKind.CARD, AiMessageContent.kind(AiMessage(2, at, false, "<msg />", 42)))
        val music = AiMessage(3, at, false, "a:\n<appmsg><type>3</type><title>歌曲</title></appmsg>", 49)
        assertEquals(AiMessageKind.MUSIC, AiMessageContent.kind(music))
        assertEquals(AiMessageKind.VIDEO, AiMessageContent.kind(AiMessage(4, at, false, "<msg />", 43)))
        val stats = AiSummaryCollector("self", "friend", { _, _ -> "" }, ZoneId.of("UTC"))
        stats.add(AiMessage(5, at, false, "a:\n位置", 48))
        stats.add(AiMessage(6, at, false, "a:\n名片", 42))
        stats.add(AiMessage(7, at, false, "<msg />", 43))
        val lines = stats.snapshot().sections().first { it.title == "消息类型" }.body
        assertTrue(lines.contains("视频 1 条") && lines.contains("位置 1 条") && lines.contains("名片 1 条"))
        assertFalse(lines.contains("红包 0 条"))
    }
}
