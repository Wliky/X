package com.x.feature.wechat

import com.x.compat.PreparedForward
import com.x.compat.PreparedImage
import com.x.compat.SnsNativeForwardResult
import com.x.compat.SnsSnapshot
import com.x.ui.SnsFakeOverlay
import org.junit.Assert.*
import org.junit.Test

class SnsForwardPlanTest {
    @Test fun `纯文字交给微信原生转发且不指定收件人`() {
        val plan = SnsForwardPlan.create("正文", PreparedForward("正文"))
        val item = plan.single()
        assertEquals(SnsForwardPlan.Kind.TEXT, item.kind)
        assertEquals(4, item.extras["Retr_Msg_Type"])
        assertEquals("正文", item.extras["Retr_Msg_content"])
        assertNativeSelection(item)
    }

    @Test fun `普通多图保留原顺序交给一次原生转发`() {
        val items = listOf(PreparedImage("b.jpg"), PreparedImage("a.jpg"))
        val plan = SnsForwardPlan.create("", PreparedForward("原文", images = items))
        val item = plan.single()
        assertEquals(SnsForwardPlan.Kind.IMAGES, item.kind)
        assertEquals("b.jpg", item.extras["Retr_File_Name"])
        assertEquals(listOf("b.jpg", "a.jpg"), item.extras["Retr_File_Path_List"])
        assertFalse(item.extras.containsKey("Retr_Msg_content"))
        assertFalse(item.extras.containsKey("Retr_Live_Video_Path"))
        assertNativeSelection(item)
    }

    @Test fun `图文保留正文及图片且内容计划不提前指定收件人`() {
        val plan = SnsForwardPlan.create("正文", PreparedForward("原文", listOf(PreparedImage("image.jpg"))))
        assertEquals(listOf(SnsForwardPlan.Kind.TEXT, SnsForwardPlan.Kind.IMAGES), plan.map { it.kind })
        assertEquals("正文", plan[0].extras["Retr_Msg_content"])
        assertEquals("image.jpg", plan[1].extras["Retr_File_Name"])
        plan.forEach(::assertNativeSelection)
    }

    @Test fun `单张实况保留图片视频与完整宿主实况关联参数`() {
        val image = live("cover.jpg", "live.mp4")
        val plan = SnsForwardPlan.create("", PreparedForward("", listOf(image)))
        val item = plan.single()
        assertEquals(SnsForwardPlan.Kind.LIVE_PHOTO, item.kind)
        assertEquals(0, item.extras["Retr_Msg_Type"])
        assertEquals("cover.jpg", item.extras["Retr_File_Name"])
        assertEquals("live.mp4", item.extras["Retr_Live_Video_Path"])
        assertEquals(2500, item.extras["Retr_Live_Duration"])
        assertEquals(123456L, item.extras["Retr_Live_Size"])
        assertFalse(item.extras.containsKey("Retr_File_Path_List"))
        assertNativeSelection(item)
    }

    @Test fun `混合多图逐项保留各自实况配对不混成普通图片列表`() {
        val images = listOf(live("a.jpg", "a.mp4"), PreparedImage("b.jpg"), live("c.jpg", "c.mp4"))
        val plan = SnsForwardPlan.create("", PreparedForward("", images))
        assertEquals(listOf(SnsForwardPlan.Kind.LIVE_PHOTO, SnsForwardPlan.Kind.IMAGES,
                SnsForwardPlan.Kind.LIVE_PHOTO), plan.map { it.kind })
        assertEquals(listOf("a.jpg", "b.jpg", "c.jpg"), plan.map { it.extras["Retr_File_Name"] })
        assertEquals(listOf("a.mp4", null, "c.mp4"), plan.map { it.extras["Retr_Live_Video_Path"] })
        assertTrue(plan.none { it.extras.containsKey("Retr_File_Path_List") })
        plan.forEach(::assertNativeSelection)
    }

    @Test fun `实况缺少时长尺寸或大小时拒绝而非只发送正文或静态图`() {
        val image = live("a.jpg", "a.mp4")
        for (invalid in listOf(image.copy(durationMs = 0), image.copy(width = 0),
                image.copy(height = 0), image.copy(sizeBytes = 0))) {
            val result = runCatching { SnsForwardPlan.create("正文", PreparedForward("正文", listOf(invalid))) }
            assertTrue(result.exceptionOrNull()?.message.orEmpty().contains("不会降为普通图片"))
        }
    }

    @Test fun `普通视频保留路径封面与原生视频类型且不关闭多选`() {
        val plan = SnsForwardPlan.create("", PreparedForward("原文", video = "v.mp4",
                videoThumb = "thumb.jpg", videoDurationMs = 4200L))
        val item = plan.single()
        assertEquals(SnsForwardPlan.Kind.VIDEO, item.kind)
        assertEquals(1, item.extras["Retr_Msg_Type"])
        assertEquals("v.mp4", item.extras["Retr_File_Name"])
        assertEquals("thumb.jpg", item.extras["Retr_Msg_thumb_path"])
        assertEquals(1, item.extras["Retr_Scene"])
        assertEquals(4, item.extras["Retr_length"])
        assertNativeSelection(item)
    }

    @Test fun `视频时长缺失时不写原生秒数而交由宿主补取`() {
        val plan = SnsForwardPlan.create("", PreparedForward("原文", video = "v.mp4", videoThumb = "thumb.jpg"))
        val item = plan.single()
        assertEquals(1, item.extras["Retr_Scene"])
        assertFalse(item.extras.containsKey("Retr_length"))
    }

    @Test fun `空内容空图片路径和混合普通视频均在打开原生页前拒绝`() {
        assertTrue(runCatching { SnsForwardPlan.create("", PreparedForward("")) }.isFailure)
        assertTrue(runCatching { SnsForwardPlan.create("正文", PreparedForward("", listOf(PreparedImage("")))) }.isFailure)
        assertTrue(runCatching { SnsForwardPlan.create("正文", PreparedForward("", listOf(PreparedImage("a.jpg")), "v.mp4")) }.isFailure)
    }

    @Test fun `图文视频与多张实况均按顺序保留为多条原生转发内容`() {
        val cases = listOf(
                PreparedForward("", listOf(PreparedImage("image.jpg"))) to
                        listOf(SnsForwardPlan.Kind.TEXT, SnsForwardPlan.Kind.IMAGES),
                PreparedForward("", video = "v.mp4", videoThumb = "thumb.jpg", videoDurationMs = 1000L) to
                        listOf(SnsForwardPlan.Kind.TEXT, SnsForwardPlan.Kind.VIDEO),
                PreparedForward("", listOf(live("a.jpg", "a.mp4"))) to
                        listOf(SnsForwardPlan.Kind.TEXT, SnsForwardPlan.Kind.LIVE_PHOTO),
                PreparedForward("", listOf(live("a.jpg", "a.mp4"), live("b.jpg", "b.mp4"))) to
                        listOf(SnsForwardPlan.Kind.TEXT, SnsForwardPlan.Kind.LIVE_PHOTO, SnsForwardPlan.Kind.LIVE_PHOTO)
        )
        cases.forEach { (source, expected) ->
            SnsForwardPlan.create("正文", source).let { plan ->
                assertEquals(expected, plan.map { it.kind })
                plan.forEach(::assertNativeSelection)
            }
        }
        assertEquals(listOf(SnsForwardPlan.Kind.LIVE_PHOTO, SnsForwardPlan.Kind.LIVE_PHOTO),
                SnsForwardPlan.create("", cases.last().first).map { it.kind })
    }

    @Test fun `原生页必须返回匹配请求成功及真实收件人才算确认`() {
        for (selected in listOf(null, "", " ", ",", " , ", "bad target")) {
            val result = SnsNativeForwardResult()
            result.acceptSelection(0, -1, selected)
            assertFalse(result.confirmed)
        }
        val result = SnsNativeForwardResult()
        result.acceptSelection(1, -1, "friend")
        assertFalse(result.confirmed)
        result.acceptSelection(0, -1, " friend ,group@chatroom,friend ")
        assertTrue(result.confirmed)
        assertEquals(listOf("friend", "group@chatroom"), result.recipients)
    }

    @Test fun `原生取消后晚到成功结果不能复活`() {
        val result = SnsNativeForwardResult()
        result.acceptSelection(0, 0, "friend")
        result.acceptSelection(0, -1, "friend")
        assertFalse(result.confirmed)
        assertTrue(result.selectionCanceled)
        assertTrue(result.recipients.isEmpty())
    }

    @Test fun `原生重复结果不会更换已确认收件人`() {
        val result = SnsNativeForwardResult()
        result.acceptSelection(0, -1, "friend")
        result.acceptSelection(0, -1, "other")
        assertTrue(result.confirmed)
        assertEquals(listOf("friend"), result.recipients)
    }

    @Test fun `每张实况独立携带自己的时长与大小而非首张元数据`() {
        val first = live("a.jpg", "a.mp4")
        val second = live("b.jpg", "b.mp4").copy(durationMs = 900, sizeBytes = 789L)
        val plan = SnsForwardPlan.create("", PreparedForward("", listOf(first, second)))
        assertEquals(listOf(2500, 900), plan.map { it.extras["Retr_Live_Duration"] })
        assertEquals(listOf(123456L, 789L), plan.map { it.extras["Retr_Live_Size"] })
    }

    @Test fun `同一原生选人回调只允许分派一次`() {
        val result = SnsNativeForwardResult()
        assertTrue(result.acceptSelection(0, -1, "friend"))
        assertFalse(result.acceptSelection(0, -1, "friend"))
        assertFalse(result.acceptSelection(0, -1, "other"))
        assertEquals(listOf("friend"), result.recipients)
    }

    @Test fun `取消开关失效和账号切换后过期选人回调不可恢复`() {
        val result = SnsNativeForwardResult()
        result.cancel()
        assertFalse(result.acceptSelection(0, -1, "friend"))
        assertFalse(result.confirmed)
        result.recordHostExit()
        assertFalse(result.hostFlowFinished)
    }

    @Test fun `选人确认和页面关闭状态都不冒充宿主流程出口`() {
        val result = SnsNativeForwardResult()
        assertFalse(result.hostFlowFinished)
        assertFalse(result.selectionCanceled)
        assertTrue(result.acceptSelection(0, -1, "friend"))
        assertTrue(result.confirmed)
        assertFalse(result.selectionCanceled)
        assertFalse(result.hostFlowFinished)
        result.cancel()
        assertFalse(result.hostFlowFinished)
        assertTrue(result.confirmed)
    }

    @Test fun `宿主done仅在真实选人确认后标记流程退出`() {
        val result = SnsNativeForwardResult()
        result.recordHostExit()
        assertFalse(result.hostFlowFinished)
        assertFalse(result.confirmed)
        assertTrue(result.acceptSelection(0, -1, "friend"))
        assertFalse(result.hostFlowFinished)
        result.recordHostExit()
        assertTrue(result.hostFlowFinished)
        result.recordHostExit()
        assertTrue(result.hostFlowFinished)
        assertEquals(listOf("friend"), result.recipients)
    }

    @Test fun `取消选人后宿主done不改变为已确认或流程完成`() {
        val result = SnsNativeForwardResult()
        assertFalse(result.acceptSelection(0, 0, "friend"))
        result.recordHostExit()
        assertFalse(result.confirmed)
        assertFalse(result.hostFlowFinished)
        assertTrue(result.recipients.isEmpty())
    }

    @Test fun `转发流程出口声明为可选目标且不阻断朋友圈预填`() {
        val spec = WeChatFeatures.FAKE_SNS_FORWARD
        assertTrue("sns_forward_done" in spec.optionalTargets)
        assertFalse("sns_forward_done" in spec.requiredTargets)
        val root = listOf(java.io.File("src/main/java/com/x"), java.io.File("app/src/main/java/com/x"))
            .first { it.isDirectory }
        val native = java.io.File(root, "compat/SnsNativeForward.kt").readText()
        val install = native.substringAfter("fun install(context: FeatureContext)")
            .substringBefore("fun requireReady()")
        assertTrue(install.contains("ready = false"))
        assertTrue(install.indexOf("context.target(\"sns_forward_done\")") <
                install.indexOf("context.hooks.hook(method"))
        assertTrue(install.contains(".getOrNull() ?: return"))
        assertFalse(install.contains("error("))
        assertFalse(install.contains("check("))
        val runtime = java.io.File(root, "feature/wechat/SnsForwardFeature.kt").readText()
        val editor = runtime.substringAfter("} else {\n                            val editorWithMedia")
            .substringBefore("} catch")
        assertFalse(editor.contains("SnsNativeForward.requireReady"))
    }

    @Test fun `卡片转发先弹模块前置转发再进入原生入口`() {
        val root = listOf(java.io.File("src/main/java/com/x"), java.io.File("app/src/main/java/com/x"))
            .first { it.isDirectory }
        val runtime = java.io.File(root, "feature/wechat/SnsForwardFeature.kt").readText()
        val open = runtime.substringAfter("fun open(").substringBefore("private fun cardNote")
        assertTrue(open.contains("SnsFakeOverlay.showForward"))
        assertTrue(open.contains("card = isCard"))
        assertTrue(open.contains("if (isCard) {"))
        assertTrue(open.contains("openCard(activity, access, snapshot, destination, scope)"))
        assertTrue(open.indexOf("SnsFakeOverlay.showForward") < open.indexOf("openCard(activity, access, snapshot, destination, scope)"))
        assertTrue(runtime.contains("destination == SnsFakeOverlay.ForwardTarget.MOMENTS"))
        assertTrue(runtime.contains("access.startLinkCardEditor(activity, snapshot)"))
        assertTrue(runtime.contains("access.startMusicCardEditor(activity, snapshot)"))
        assertTrue(runtime.contains("access.startFinderCardEditor(activity, snapshot)"))
        assertTrue(runtime.contains("access.cardForwardExtras(snapshot)"))
        val overlay = java.io.File(root, "ui/SnsFakeOverlay.kt").readText()
        val dialog = overlay.substringAfter("private fun ForwardDialog").substringBefore("private fun ClearForm")
        assertTrue(dialog.contains("content.card || scope in scopes"))
        assertTrue(dialog.contains("if (content.card) onForward(scope ?: ForwardScope.TEXT, target)"))
        assertFalse(dialog.contains("if (canForward && !content.card)"))
        assertTrue(dialog.contains("if (scopes.isNotEmpty())"))
        assertTrue(dialog.contains("ForwardTarget.MOMENTS"))
        assertTrue(dialog.indexOf("if (scopes.isNotEmpty())") < dialog.indexOf("转发去向"))
    }

    @Test fun `卡片动态不能进入原生聊天转发`() {
        for (type in SnsSnapshot.CARD_TYPES) {
            val snapshot = SnsSnapshot("sns-card", "正文", type, emptyList(), nativeContentObj = Any())
            assertTrue(snapshot.isCard)
            assertFalse("type=$type", forwardUsesNativeChat(SnsFakeOverlay.ForwardTarget.CHAT, snapshot))
            assertFalse("type=$type", forwardUsesNativeChat(SnsFakeOverlay.ForwardTarget.MOMENTS, snapshot))
        }
        for (type in listOf(SnsSnapshot.IMAGE, SnsSnapshot.LIVE_PHOTO, SnsSnapshot.VIDEO, SnsSnapshot.VIDEO_ALT)) {
            val snapshot = SnsSnapshot("sns-media", "正文", type, emptyList())
            assertFalse(snapshot.isCard)
            assertTrue("type=$type", forwardUsesNativeChat(SnsFakeOverlay.ForwardTarget.CHAT, snapshot))
            assertFalse("type=$type", forwardUsesNativeChat(SnsFakeOverlay.ForwardTarget.MOMENTS, snapshot))
        }
    }

    private fun live(image: String, video: String) = PreparedImage(image, video,
            durationMs = 2500, width = 1920, height = 1080, sizeBytes = 123456L, coverTimeMs = 900)

    private fun assertNativeSelection(item: SnsForwardPlan.Segment) {
        assertEquals(false, item.extras["Retr_MsgQuickShare"])
        assertFalse(item.extras.containsKey("Select_Conv_User"))
        assertFalse(item.extras.containsKey("Retr_MsgTalker"))
        assertFalse(item.extras.containsKey("x_silent_repeat"))
    }
}
