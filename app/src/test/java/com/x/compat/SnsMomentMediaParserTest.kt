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

    private class UrlMedia(val d: String, val e: Int = 2, val image: String, val thumb: String)
    private class CardMedia(val d: String, val e: Int, val image: String, val thumb: String)
    private class ContentObj(
            val d: String = "",
            val e: Int,
            val f: String = "",
            val g: String = "",
            val m: String = "",
            val h: List<CardMedia> = emptyList()
    )
    private class Timeline(
            val Id: String = "sns-card",
            val ContentDesc: String = "",
            val ContentObj: Any? = null,
            val snsExcerptUrl: String = ""
    )
    private class FinderContent(val e: Int, val o: Any? = null)

    @Test fun `媒体项保留原图与缩略图地址`() {
        val parsed = SnsMomentMediaParser.parse(
                UrlMedia("media-id", image = "http://shmmsns.qpic.cn/a/0", thumb = "http://shmmsns.qpic.cn/a/150"),
                SnsSnapshot.IMAGE
        )
        assertEquals("http://shmmsns.qpic.cn/a/0", parsed.url)
        assertEquals("http://shmmsns.qpic.cn/a/150", parsed.thumbUrl)
    }

    @Test fun `链接卡片提取标题链接与封面缩略图`() {
        val timeline = Timeline(
                ContentObj = ContentObj(
                        e = 3,
                        f = "当前微信版本不支持展示该内容",
                        g = "https://support.weixin.qq.com/update/",
                        h = listOf(CardMedia("cover", 2,
                                "http://szmmsns.qpic.cn/mmsns/a/0", "http://szmmsns.qpic.cn/mmsns/a/150"))
                )
        )
        val snapshot = SnsTimelineSnapshotParser.parse(timeline)!!
        assertEquals("sns-card", snapshot.id)
        assertEquals(3, snapshot.type)
        assertEquals("当前微信版本不支持展示该内容\nhttps://support.weixin.qq.com/update/", snapshot.text)
        assertEquals("https://support.weixin.qq.com/update/", snapshot.link)
        assertEquals("当前微信版本不支持展示该内容", snapshot.title)
        assertEquals("https://support.weixin.qq.com/update/", snapshot.contentUrl)
        assertEquals("http://szmmsns.qpic.cn/mmsns/a/150", snapshot.coverUrl)
        assertTrue(snapshot.isCard)
        assertTrue(snapshot.hasCard)
        assertTrue(snapshot.hasMedia.not())
        assertFalse(snapshot.hasMedia)
        assertFalse(snapshot.unsupported)
    }

    @Test fun `视频号动态无正文也能识别为可转发卡片`() {
        val snapshot = SnsTimelineSnapshotParser.parse(Timeline(
                ContentObj = FinderContent(e = 28, o = Any())
        ))!!
        assertEquals(28, snapshot.type)
        assertEquals("", snapshot.text)
        assertTrue(snapshot.isCard)
        assertTrue(snapshot.hasCard)
        assertFalse(snapshot.unsupported)
        assertNotNull(snapshot.nativeContentObj)
    }

    @Test fun `非媒体动态链接可由摘要地址兜底且纯文本仍可转发`() {
        val card = SnsTimelineSnapshotParser.parse(Timeline(
                ContentObj = ContentObj(e = 7, f = "标题"),
                snsExcerptUrl = "https://example.com/share"
        ))!!
        assertEquals("标题\nhttps://example.com/share", card.text)
        assertEquals("https://example.com/share", card.link)
        assertEquals("", card.coverUrl)
        assertTrue(card.hasMedia.not())

        val text = SnsTimelineSnapshotParser.parse(Timeline(
                ContentDesc = "正文",
                ContentObj = ContentObj(e = 2)
        ))!!
        assertEquals("正文", text.text)
        assertEquals("", text.link)
        assertTrue(text.isCard)
        assertFalse(text.unsupported)

        assertNull(SnsTimelineSnapshotParser.parse(Timeline(ContentObj = ContentObj(e = 3))))
    }

    @Test fun `图片视频类型不把内容字段降级为卡片文本`() {
        val timeline = Timeline(
                ContentDesc = "正文",
                ContentObj = ContentObj(
                        e = 1,
                        f = "非卡片标题",
                        g = "https://example.com/ignore",
                        h = listOf(CardMedia("img", 2,
                                "http://shmmsns.qpic.cn/b/0", "http://shmmsns.qpic.cn/b/150"))
                )
        )
        val snapshot = SnsTimelineSnapshotParser.parse(timeline)!!
        assertEquals("正文", snapshot.text)
        assertEquals("", snapshot.link)
        assertEquals("", snapshot.coverUrl)
        assertTrue(snapshot.hasMedia)
        assertFalse(snapshot.hasCard)
        assertTrue(snapshot.hasMedia)
        assertFalse(snapshot.isCard)
    }

    @Test fun `卡片类型按用途进入对应宿主转发入口`() {
        val expected = mapOf(
                3 to SnsCardRoute.LINK,
                4 to SnsCardRoute.MUSIC,
                42 to SnsCardRoute.MUSIC,
                47 to SnsCardRoute.MUSIC,
                28 to SnsCardRoute.FINDER,
                36 to SnsCardRoute.FINDER,
                14 to SnsCardRoute.UNSUPPORTED,
                18 to SnsCardRoute.UNSUPPORTED,
                19 to SnsCardRoute.UNSUPPORTED
        )
        assertEquals(SnsSnapshot.CARD_TYPES, expected.keys)
        for ((type, route) in expected) {
            val snapshot = SnsTimelineSnapshotParser.parse(Timeline(
                    ContentObj = ContentObj(e = type, f = "卡片标题")
            ))!!
            assertEquals(type, snapshot.type)
            assertTrue(snapshot.isCard)
            assertTrue(snapshot.hasCard)
            assertFalse(snapshot.hasMedia)
            assertFalse(snapshot.unsupported)
            assertEquals(route, snapshot.cardRoute())
        }
    }

    private class FinderFeed(val title: String)
    private class FinderContentObj(val e: Int, val f: String = "", val o: FinderFeed? = null)
    private class FinderTimeline(val Id: String = "sns-finder", val ContentObj: Any?)

    @Test fun `视频号动态保留原生内容并区分长视频入口`() {
        val snapshot = SnsTimelineSnapshotParser.parse(FinderTimeline(
                ContentObj = FinderContentObj(e = 28, f = "视频号标题", o = FinderFeed("内容"))
        ))!!
        assertEquals(28, snapshot.type)
        assertEquals("视频号标题", snapshot.title)
        assertTrue(snapshot.isCard)
        assertTrue(snapshot.hasCard)
        assertFalse(snapshot.unsupported)
        assertEquals(SnsCardRoute.FINDER, snapshot.cardRoute())
        assertNotNull(snapshot.nativeContentObj)

        val longVideo = SnsTimelineSnapshotParser.parse(FinderTimeline(
                ContentObj = FinderContentObj(e = 36, f = "长视频", o = FinderFeed("内容"))
        ))!!
        assertEquals(36, longVideo.type)
        assertTrue(longVideo.hasCard)
        assertFalse(longVideo.unsupported)
        assertEquals(SnsCardRoute.FINDER, longVideo.cardRoute())
    }

    @Test fun `动态正文与卡片描述分离且正文留给编辑页预填`() {
        val snapshot = SnsTimelineSnapshotParser.parse(Timeline(
                Id = "sns-caption",
                ContentDesc = "原动态正文",
                ContentObj = ContentObj(
                        e = 3,
                        d = "卡片原生描述",
                        f = "卡片标题",
                        g = "https://example.com/article",
                        m = "<objNoteLink/>",
                        h = listOf(CardMedia("cover", 2,
                                "http://szmmsns.qpic.cn/mmsns/a/0", "http://szmmsns.qpic.cn/mmsns/a/150"))
                )
        ))!!
        assertEquals("原动态正文", snapshot.caption)
        assertEquals("卡片原生描述", snapshot.desc)
        assertEquals("卡片标题", snapshot.title)
        assertEquals("https://example.com/article", snapshot.contentUrl)
        assertFalse(snapshot.text.contains("objNoteLink"))
        assertFalse(snapshot.text.contains("卡片原生描述"))
    }

    @Test fun `卡片转发按原生对象序列化且音乐使用原生音乐插件与类型`() {
        val source = sourceFile("compat/SnsMomentAccess.kt").readText()
        val cards = source.substringAfter("fun cardForwardExtras(snapshot")
                .substringBefore("private fun singleton")
        val editors = source.substringAfter("fun startLinkCardEditor")
                .substringBefore("private fun musicShareObject")
        for ((name, section) in mapOf("卡片参数" to cards, "编辑页" to editors)) {
            assertFalse(name, section.contains("resolveOrDownload"))
            assertFalse(name, section.contains("materialize("))
            assertFalse(name, section.contains("triggerImageDownload"))
            assertFalse(name, section.contains("triggerVideoDownload"))
        }
        assertFalse(source.contains("buildLinkCardXml"))
        assertFalse(source.contains("buildMusicCardXml"))
        assertFalse(source.contains("snsCardForwardExtras"))
        assertFalse(source.contains("_wxmusicvideoobject_"))
        assertTrue(cards.contains("linkCardSelectionExtras"))
        assertTrue(cards.contains("Select_Conv_Type"))
        assertTrue(cards.contains("webview_params"))
        assertTrue(cards.contains("sendLinkCard"))
        assertTrue(cards.contains("linkCardXml"))
        assertTrue(cards.contains("<thumburl>"))
        assertTrue(cards.contains("<sourcedisplayname>"))
        assertTrue(cards.contains("SendMsgEvent"))
        assertFalse(cards.contains("SendAppMsgEvent"))
        assertFalse(cards.contains("jsapiargs"))
        assertTrue(cards.contains("newAppMessage(0x5c)"))
        assertTrue(cards.contains("musicPluginClass"))
        assertTrue(cards.contains("<musicShareItem>"))
        assertTrue(cards.contains("attachAppPlugin"))
        assertTrue(cards.contains("serializeAppMessage"))
        assertTrue(cards.contains("finderCardXml"))
        assertTrue(cards.contains("nativeCardExtras(xml, 2)"))
        assertTrue(cards.contains("nativeCardExtras(xml, 18)"))
        assertTrue(cards.contains("ForwardParams_ReportFromScene"))
        assertFalse(cards.contains("Retr_MsgQuickShare"))
        assertFalse(cards.contains("Select_Conv_User"))
        assertFalse(cards.contains("Retr_MsgTalker"))
        assertFalse(cards.contains("finderShareClick"))
        assertFalse(cards.contains("finderMegaShareClick"))
        assertTrue(editors.contains("ksnsupload_finder_object_xml"))
        assertTrue(editors.contains("finderFeedSerializer"))
        assertTrue(editors.contains("Ksnsupload_imgurl"))
        assertTrue(editors.contains("ShareUrlOriginal"))
        assertTrue(editors.contains("sns_upload_is_show_dialog"))
        assertTrue(editors.contains("\"Ksnsupload_width\", 0x280"))
        assertTrue(editors.contains("\"Ksnsupload_type\", 1"))
        assertTrue(editors.contains("\"Ksnsupload_type\", 0x25"))
        assertTrue(editors.contains("WXMusicVideoObject"))
        assertTrue(editors.contains("WXMusicVipInfo"))
        assertTrue(editors.contains("WXMediaMessage"))
        assertTrue(editors.contains("SendMessageToWX\\\$Req"))
        assertTrue(editors.contains("toBundle"))
        assertTrue(editors.contains("music_mv_cover_url"))
        assertTrue(editors.contains("Ksnsupload_musicid"))
        assertFalse(editors.contains("ksnsis_music"))
        assertFalse(editors.contains("KThrid_app"))
        assertFalse(editors.contains("KSnsAction"))
        assertFalse(editors.contains("ksnsupload_link_desc\", desc"))
        assertTrue(editors.contains("Kdescription\", snapshot.caption"))
        assertFalse(source.contains("submitCard("))
        assertFalse(source.contains("openLinkCardEditor"))
        assertFalse(source.contains("openFinderCardEditor"))
        val prepare = source.substringAfter("fun prepare(").substringBefore("private fun prepareImages")
        assertTrue(prepare.contains("else -> PreparedForward(snapshot.text)"))
    }

    @Test fun `卡片原生转发只保留原生选人参数且不写入卡片内容`() {
        val extras = mapOf(
                "Retr_Msg_Type" to 2,
                "Retr_Msg_content" to "<msg></msg>",
                "Multi_Retr" to true,
                "Retr_go_to_chattingUI" to false,
                "Retr_show_success_tips" to true
        )
        assertEquals(2, extras["Retr_Msg_Type"])
        assertFalse(extras.containsKey("Retr_MsgQuickShare"))
        assertFalse(extras.containsKey("Select_Conv_User"))
        assertFalse(extras.containsKey("Retr_MsgTalker"))
        assertTrue(extras["Retr_Msg_content"].toString().contains("<msg>"))
        assertFalse(extras["Retr_Msg_content"].toString().contains("原动态正文"))
    }

    @Test fun `转发结果只记录原始留言并交给宿主原生发送`() {
        val source = sourceFile("compat/SnsNativeForward.kt").readText()
        assertTrue(source.contains("custom_send_text"))
        assertTrue(source.contains("mergeCustomText"))
        assertTrue(source.contains("current.result.customSendText"))
        assertTrue(source.contains("if (!current.direct && requestCode == 0 && current.result.confirmed)"))
        assertTrue(source.contains("startLinkSelect"))
        val runtime = sourceFile("feature/wechat/SnsForwardFeature.kt").readText()
        assertTrue(runtime.contains("SnsNativeForward.start(activity, extras, snapshot.caption"))
        assertTrue(runtime.contains("SnsNativeForward.startLinkSelect"))
    }

    private fun sourceFile(relative: String): java.io.File =
            listOf(java.io.File("src/main/java/com/x"), java.io.File("app/src/main/java/com/x"))
                    .map { java.io.File(it, relative) }
                    .first { it.isFile }
}
