package com.x.feature.wechat

import com.x.config.ConfigDocument
import com.x.config.XSettings
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

class GroupActivityTest {
    private val local = "100@chatroom"
    private val shared = "200@chatroom"
    private val other = "300@chatroom"
    private val both = GroupActivityPolicy(local = true, send = setOf(shared), autoSend = true)
    private val changes = listOf(GroupActivity.Change("alice", "", null), GroupActivity.Change("bob", "旧昵称", "新昵称"))
    private val inserted = mutableListOf<String>()
    private val sent = mutableListOf<String>()
    private val now = LocalDateTime.of(2026, 5, 1, 8, 9, 7).atZone(ZoneId.systemDefault()).toEpochSecond()

    private fun notify(policy: GroupActivityPolicy, room: String, active: () -> Boolean = { true }) {
        policy.deliver(room, changes, active, { "公开群名" }, { "公开昵称" }, inserted::add, sent::add, now)
    }

    private fun source(vararg entries: Pair<String, String>): ByteArray {
        fun field(tag: Int, value: ByteArray) = byteArrayOf(tag.toByte(), value.size.toByte()) + value
        val data = java.io.ByteArrayOutputStream()
        for ((id, name) in entries) {
            data.write(field(10, field(10, id.toByteArray()) + field(18, name.toByteArray())))
        }
        return data.toByteArray()
    }

    @Test fun localSystemNoticeDefaultsToEveryRoomAndHonorsSelectedRooms() {
        notify(GroupActivityPolicy(), other)
        assertEquals(listOf("公开昵称退出了群聊", "旧昵称设置群内昵称为\"新昵称\""), inserted)
        assertTrue(sent.isEmpty())
        inserted.clear()
        val selected = GroupActivityPolicy(localRooms = setOf(local))
        notify(selected, other)
        notify(selected, shared)
        assertTrue(inserted.isEmpty())
        notify(selected, local)
        assertEquals(2, inserted.size)
    }

    @Test fun inactiveAndEmptyChangesStaySilent() {
        notify(GroupActivityPolicy(local = false), shared)
        notify(both, shared) { false }
        both.deliver(shared, emptyList(), { true }, { "群" }, { "昵称" }, inserted::add, sent::add, now)
        assertTrue(inserted.isEmpty() && sent.isEmpty())
    }

    @Test fun localAndAutoSendCanTriggerTogether() {
        notify(both, local)
        assertTrue(sent.isEmpty())
        assertEquals(listOf("公开昵称退出了群聊", "旧昵称设置群内昵称为\"新昵称\""), inserted)
        inserted.clear()
        notify(both, shared)
        assertEquals(listOf("公开昵称退出了群聊", "旧昵称设置群内昵称为\"新昵称\""), inserted)
        assertEquals(listOf("公开群名退群通知\n用户：公开昵称\n昵称：公开昵称\nID：alice\n时间：2026-05-01 08:09:07\n\n" +
                "公开群名改名通知：\n用户：公开昵称\n昵称：旧昵称\n新昵称：新昵称\nID：bob\n时间：2026-05-01 08:09:07"), sent)
        inserted.clear()
        val localOff = both.copy(local = false)
        notify(localOff, shared)
        assertTrue(inserted.isEmpty())
        assertEquals(2, sent.size)
        notify(localOff.copy(autoSend = false), shared)
        assertEquals(2, sent.size)
    }

    @Test fun localOnlyPolicyNeverSends() {
        notify(GroupActivityPolicy(), other)
        assertEquals(2, inserted.size)
        assertTrue(sent.isEmpty())
    }

    @Test fun permissionLostWhilePreparingTextCancelsBothRoutes() {
        var active = true
        notify(both, local) { active.also { active = false } }
        active = true
        notify(both, shared) { active.also { active = false } }
        assertTrue(sent.isEmpty() && inserted.isEmpty())
    }

    @Test fun scopesRoundTripPerAccountAndRejectNonGroups() {
        val policy = GroupActivityPolicy(local = false, localRooms = setOf(local), send = setOf(shared),
                autoSend = true, sendTemplates = mapOf(GroupNotice.LEAVE to "{group} {name}"))
        val raw = policy.save("", "self")
        val stale = """{"self":{"local":["$local"],"rename":true}}"""
        assertEquals(policy, GroupActivityPolicy.read(policy.save(stale, "self"), "self"))
        val second = GroupActivityPolicy(send = setOf(other), autoSend = true)
        val combined = second.save(raw, "second")
        val key = XSettings.KEY_GROUP_ACTIVITY
        val exported = ConfigDocument.encode(mapOf(key to combined), "wechat")
        val saved = ConfigDocument.decode(exported, "wechat")[key] as String
        assertEquals(policy, GroupActivityPolicy.read(saved, "self"))
        assertEquals(second, GroupActivityPolicy.read(saved, "second"))
        assertEquals(GroupActivityPolicy(), GroupActivityPolicy.read("broken", "self"))
        assertThrows(IllegalArgumentException::class.java) {
            GroupActivityPolicy(send = setOf("friend")).save("", "self")
        }
        assertThrows(IllegalArgumentException::class.java) {
            GroupActivityPolicy(localRooms = setOf("friend")).save("", "self")
        }
        assertThrows(IllegalArgumentException::class.java) {
            GroupActivityPolicy.validate(raw.replace(shared, "friend"))
        }
    }

    @Test fun snapshotsAndRemovedMembers() {
        val data = source("self" to "", "alice" to "甲", "bob" to "乙")
        val oldMembers = "self;alice;bob"
        assertEquals(mapOf("self" to "", "alice" to "甲", "bob" to "乙"),
                GroupActivity.snapshot("self", oldMembers, data))
        assertNull(GroupActivity.snapshot("self", "self;alice", data))
        assertNull(GroupActivity.snapshot("self", "self;self;alice;bob", data))
        assertNull(GroupActivity.snapshot("other", oldMembers, data))
        assertEquals(listOf("alice"), GroupActivity.removedMembers("self", oldMembers, listOf("self", "bob")))
        assertEquals(listOf("alice"), GroupActivity.removedMembers("self", "self;alice;alice", listOf("self")))
        assertEquals(listOf("alice"), GroupActivity.removedMembers("self", "self;alice", emptyList()))
        assertTrue(GroupActivity.removedMembers("self", "self;a;b;c;d", listOf("self")).isEmpty())
        assertEquals(listOf(GroupActivity.Change("alice", "甲", null)),
                GroupActivity.leaveChanges("self", oldMembers, listOf("self", "bob"), data))
        assertEquals(listOf(GroupActivity.Change("alice", "", null)),
                GroupActivity.leaveChanges("self", oldMembers, listOf("self", "bob"), null))
    }

    @Test fun renameChangesDiffRoomData() {
        val old = source("self" to "自己", "alice" to "旧", "bob" to "", "carol" to "丙")
        assertEquals(listOf(GroupActivity.Change("alice", "旧", "新"), GroupActivity.Change("bob", "", "乙")),
                GroupActivity.renameChanges(old,
                        source("self" to "自己", "alice" to "新", "bob" to "乙", "carol" to "丙", "dave" to "丁")))
        assertTrue(GroupActivity.renameChanges(old, old).isEmpty())
        assertEquals(listOf(GroupActivity.Change("carol", "丙", "")),
                GroupActivity.renameChanges(old, source("self" to "自己", "alice" to "旧", "bob" to "", "carol" to "")))
        assertEquals(listOf(GroupActivity.Change("alice", "旧", "新")),
                GroupActivity.renameChanges(old, source("self" to "自己", "alice" to "新")))
        assertTrue(GroupActivity.renameChanges(old, byteArrayOf(1)).isEmpty())
        assertEquals(mapOf("self" to "", "alice" to "旧"),
                GroupActivity.names(source("self" to "self", "alice" to "旧")))
    }

    @Test fun variablesMatchTheTwoEvents() {
        val common = setOf("{nickname}", "{name}", "{id}", "{group}", "{time}")
        assertEquals(common, GroupNotice.LEAVE.variables.keys)
        assertEquals(common + "{newName}", GroupNotice.RENAME.variables.keys)
        assertEquals("新昵称", GroupNotice.RENAME.variables["{newName}"])
        assertThrows(IllegalArgumentException::class.java) { GroupNotice.LEAVE.validate("{memberCount}") }
        assertThrows(IllegalArgumentException::class.java) { GroupNotice.RENAME.validate("{memberCount}") }
        assertThrows(IllegalArgumentException::class.java) { GroupNotice.LEAVE.validate("{newName}") }
        assertThrows(IllegalArgumentException::class.java) { GroupNotice.LEAVE.validate("a".repeat(501)) }
        GroupNotice.LEAVE.validate("{id}")
        GroupNotice.RENAME.validate("{id}")
        assertEquals(GroupNotice.RENAME, GroupActivity.Change("a", "甲", "").event)
        assertEquals(GroupNotice.LEAVE, GroupActivity.Change("a", "甲", null).event)
    }

    @Test fun defaultTexts() {
        assertEquals("{group}退群通知\n用户：{nickname}\n昵称：{name}\nID：{id}\n时间：{time}",
                GroupNotice.LEAVE.defaultText)
        assertEquals("{group}改名通知：\n用户：{nickname}\n昵称：{name}\n新昵称：{newName}\nID：{id}\n时间：{time}",
                GroupNotice.RENAME.defaultText)
        assertEquals("{group}退群通知", GroupNotice.LEAVE.cardTitle)
        assertEquals("{group}改名通知", GroupNotice.RENAME.cardTitle)
        assertEquals("{name}退出了群聊\n{id}\n{time}", GroupNotice.LEAVE.cardSubtitle)
        assertEquals("{name}将群昵称设置为{newName}\n{time}", GroupNotice.RENAME.cardSubtitle)
    }

    @Test fun localRefreshWaitsWhenAutoSendRuns() {
        var refreshed = 0
        both.deliver(shared, changes, { true }, { "公开群名" }, { "公开昵称" },
                { inserted.add(it) }, { sent.add(it) }, now, null, { refreshed++ })
        assertEquals(2, inserted.size)
        assertEquals(1, sent.size)
        assertEquals(0, refreshed)
        GroupActivityPolicy().deliver(local, changes, { true }, { "公开群名" }, { "公开昵称" },
                { inserted.add(it) }, { sent.add(it) }, now, null, { refreshed++ })
        assertEquals(1, refreshed)
        var second = 0
        GroupActivityPolicy(localRooms = setOf(local)).deliver(other, changes, { true }, { "公开群名" }, { "公开昵称" },
                { inserted.add(it) }, { sent.add(it) }, now, null, { second++ })
        assertEquals(0, second)
    }

    @Test fun templatesRoundTripWithFixedTimeAndOnePassSubstitution() {
        val policy = GroupActivityPolicy(local = true, send = setOf(shared), autoSend = true,
                sendTemplates = mapOf(
                        GroupNotice.LEAVE to "{time} [{group}] {name} 退群了",
                        GroupNotice.RENAME to "{nickname} 在{group}将 {name} 改成 {newName}"))
        val key = XSettings.KEY_GROUP_ACTIVITY
        val bytes = ConfigDocument.encode(mapOf(key to policy.save("", "owner")), "wechat")
        val saved = GroupActivityPolicy.read(ConfigDocument.decode(bytes, "wechat")[key] as String, "owner")
        assertEquals(policy, saved)
        saved.deliver(shared, changes, { true }, { "读书会" }, { "公开昵称" }, inserted::add, sent::add, now)
        assertEquals(listOf("2026-05-01 08:09:07 [读书会] 公开昵称 退群了\n\n" +
                "公开昵称 在读书会将 旧昵称 改成 新昵称"), sent)
        sent.clear()
        var groupsRead = 0
        val alias = listOf(GroupActivity.Change("alice", "", null),
                GroupActivity.Change("bob", "乙", ""), GroupActivity.Change("c", "丙", "新"))
        saved.deliver(shared, alias, { true }, { id ->
            assertEquals(shared, id)
            groupsRead++
            "读书会"
        }, { id ->
            when (id) {
                "alice" -> "甲{time}"
                "bob" -> "乙{time}"
                "c" -> "小丙"
                else -> error("无需额外读取")
            }
        }, inserted::add, sent::add, now)
        assertEquals(1, groupsRead)
        assertEquals(listOf("2026-05-01 08:09:07 [读书会] 甲{time} 退群了\n\n" +
                "乙{time} 在读书会将 乙 改成 乙{time}\n\n" +
                "小丙 在读书会将 丙 改成 新"), sent)
    }

    @Test fun missingLabelsBlankTemplatesAndDefaultTextUseSafeFallbacks() {
        val policy = GroupActivityPolicy(local = false, send = setOf(shared), autoSend = true,
                sendTemplates = mapOf(GroupNotice.LEAVE to "{group} {name} {nickname}", GroupNotice.RENAME to "   "))
        var groupCalls = 0
        var memberCalls = 0
        policy.deliver(shared, listOf(changes.first(), GroupActivity.Change("bob", "乙", "")),
                { true }, { groupCalls++; "" }, { memberCalls++; "" }, inserted::add, sent::add, now)
        assertEquals(listOf("本群 有成员 有成员\n\n" +
                "本群改名通知：\n用户：有成员\n昵称：乙\n新昵称：有成员\nID：bob\n时间：2026-05-01 08:09:07"), sent)
        assertEquals(1, groupCalls)
        assertEquals(2, memberCalls)
    }

    @Test fun cardStyleUsesCardTemplatesAndSeparateSubmit() {
        val policy = GroupActivityPolicy(local = false, send = setOf(shared), autoSend = true,
                sendStyle = GroupSendStyle.CARD,
                sendTemplates = mapOf(GroupNotice.LEAVE to "文字 {name}", GroupNotice.RENAME to "文字 {newName}"),
                cardTemplates = mapOf(GroupNotice.LEAVE to "卡片 {group} {name}",
                        GroupNotice.RENAME to "卡片 {group} {nickname} {newName}"))
        val cards = mutableListOf<Pair<String, String>>()
        policy.deliver(shared, changes, { true }, { "公开群名" }, { "公开昵称" },
                inserted::add, sent::add, now, submitCard = { title, subtitle, _ -> cards.add(title to subtitle) })
        assertTrue(sent.isEmpty() && inserted.isEmpty())
        assertEquals(listOf(
                "卡片 公开群名 公开昵称" to "公开昵称退出了群聊\nalice\n2026-05-01 08:09:07",
                "卡片 公开群名 公开昵称 新昵称" to "旧昵称将群昵称设置为新昵称\n2026-05-01 08:09:07"), cards)
    }

    @Test fun cardDefaultsUseLocalNoticeLayoutAndFallbacks() {
        val policy = GroupActivityPolicy(local = false, send = setOf(shared), autoSend = true,
                sendStyle = GroupSendStyle.CARD)
        val cards = mutableListOf<Pair<String, String>>()
        policy.deliver(shared, changes, { true }, { "公开群名" }, { "公开昵称" },
                inserted::add, sent::add, now, submitCard = { title, subtitle, _ -> cards.add(title to subtitle) })
        assertEquals(listOf(
                "公开群名退群通知" to "公开昵称退出了群聊\nalice\n2026-05-01 08:09:07",
                "公开群名改名通知" to "旧昵称将群昵称设置为新昵称\n2026-05-01 08:09:07"), cards)
        cards.clear()
        policy.deliver(shared, listOf(GroupActivity.Change("c", "旧名", ""), GroupActivity.Change("d", "", null)),
                { true }, { "" }, { "" }, inserted::add, sent::add, now,
                submitCard = { title, subtitle, _ -> cards.add(title to subtitle) })
        assertEquals(listOf(
                "本群改名通知" to "旧名将群昵称设置为有成员\n2026-05-01 08:09:07",
                "本群退群通知" to "有成员退出了群聊\nd\n2026-05-01 08:09:07"), cards)
    }

    @Test fun cardSubtitlesUseCustomTemplatesWithDefaults() {
        val policy = GroupActivityPolicy(local = false, send = setOf(shared), autoSend = true,
                sendStyle = GroupSendStyle.CARD,
                cardTemplates = mapOf(GroupNotice.LEAVE to "标题 {group}"),
                cardSubtitles = mapOf(
                        GroupNotice.LEAVE to "副标题 {name} {id} {time}",
                        GroupNotice.RENAME to "{group} {nickname} {name} {newName}"))
        val cards = mutableListOf<Pair<String, String>>()
        policy.deliver(shared, changes, { true }, { "公开群名" }, { "公开昵称" },
                inserted::add, sent::add, now, submitCard = { title, subtitle, _ -> cards.add(title to subtitle) })
        assertEquals(listOf(
                "标题 公开群名" to "副标题 公开昵称 alice 2026-05-01 08:09:07",
                "公开群名改名通知" to "公开群名 公开昵称 旧昵称 新昵称"), cards)
    }

    @Test fun cardStyleRoundTripKeepsTemplateSets() {
        val text = mapOf(GroupNotice.LEAVE to "文字 {name}")
        val card = mapOf(GroupNotice.RENAME to "卡片 {newName}")
        val subtitles = mapOf(GroupNotice.LEAVE to "副标题 {id}")
        val policy = GroupActivityPolicy(local = false, send = setOf(shared), autoSend = true,
                sendStyle = GroupSendStyle.CARD, sendTemplates = text, cardTemplates = card,
                cardSubtitles = subtitles)
        val saved = GroupActivityPolicy.read(policy.save("", "owner"), "owner")
        assertEquals(policy, saved)
        assertEquals(text, saved.sendTemplates)
        assertEquals(card, saved.cardTemplates)
        assertEquals(subtitles, saved.cardSubtitles)
    }

    @Test fun invalidCardTemplatesCannotBeSavedOrImported() {
        for (bad in listOf("{remark}", "a".repeat(501))) {
            assertThrows(IllegalArgumentException::class.java) {
                both.copy(cardTemplates = mapOf(GroupNotice.LEAVE to bad)).save("", "self")
            }
            assertThrows(IllegalArgumentException::class.java) {
                both.copy(cardTemplates = mapOf(GroupNotice.RENAME to bad)).save("", "self")
            }
            assertThrows(IllegalArgumentException::class.java) {
                both.copy(cardSubtitles = mapOf(GroupNotice.LEAVE to bad)).save("", "self")
            }
            assertThrows(IllegalArgumentException::class.java) {
                both.copy(cardSubtitles = mapOf(GroupNotice.RENAME to bad)).save("", "self")
            }
        }
        val raw = both.copy(cardTemplates = mapOf(GroupNotice.RENAME to "{newName}")).save("", "owner")
        assertThrows(IllegalArgumentException::class.java) {
            GroupActivityPolicy.validate(raw.replace("{newName}", "{memberCount}"))
        }
        val subtitle = both.copy(cardSubtitles = mapOf(GroupNotice.LEAVE to "{id}")).save("", "owner")
        assertThrows(IllegalArgumentException::class.java) {
            GroupActivityPolicy.validate(subtitle.replace("{id}", "{memberCount}"))
        }
    }

    @Test fun cardXmlUsesTypeFiveAndFixedSource() {
        val xml = GroupActivityCard.xml("公开群名改名 <&>", "旧昵称将群昵称设置为新昵称\n2026-05-01 08:09:07",
                "https://wx.qlogo.cn/a?x=1&y=2")
        assertTrue(xml.contains("<type>5</type>"))
        assertTrue(xml.contains("<title>公开群名改名 &lt;&amp;&gt;</title>"))
        assertTrue(xml.contains("<des>旧昵称将群昵称设置为新昵称\n2026-05-01 08:09:07</des>"))
        assertFalse(xml.contains("appid"))
        assertFalse(xml.contains("<appinfo>"))
        assertFalse(xml.contains("<sourceusername>"))
        assertFalse(xml.contains("<sourcedisplayname>"))
        assertFalse(xml.contains("群成员动态"))
        assertTrue(xml.contains("<thumburl>https://wx.qlogo.cn/a?x=1&amp;y=2</thumburl>"))
        assertFalse(xml.contains("group_activity"))
    }

    @Test fun systemNoticeTemplates() {
        val link = { name: String, member: String -> GroupActivityLinks.text(name, local, member) }
        fun linked(member: String, name: String) =
                "<_wc_custom_link_ color=\"#54688F\" href=\"${GroupActivityLinks.uri(local, member)}\">$name</_wc_custom_link_>"
        assertEquals("${linked("alice", "公开昵称")}退出了群聊",
                GroupSystemNotice.render(GroupActivity.Change("alice", "旧名", null), { "公开昵称" }, link))
        assertEquals("${linked("bob", "公开昵称")}设置群内昵称为\"新名\"",
                GroupSystemNotice.render(GroupActivity.Change("bob", "", "新名"), { "公开昵称" }, link))
        assertEquals("${linked("c", "旧名")}设置群内昵称为\"公开昵称\"",
                GroupSystemNotice.render(GroupActivity.Change("c", "旧名", ""), { "公开昵称" }, link))
        assertEquals("${linked("d", "旧名")}设置群内昵称为\"新名\"",
                GroupSystemNotice.render(GroupActivity.Change("d", "旧名", "新名"), { "公开昵称" }, link))
        assertEquals("有成员退出了群聊",
                GroupSystemNotice.render(GroupActivity.Change("e", "", null), { "" }, null))
        assertEquals("有成员设置群内昵称为\"有成员\"",
                GroupSystemNotice.render(GroupActivity.Change("h", "", ""), { "" }, null))
        assertEquals("旧设置群内昵称为\"x&lt;&amp;&gt;y\"",
                GroupSystemNotice.render(GroupActivity.Change("f", "旧", "x<&>y"), { "a<&>b" }, null))
        assertEquals("有成员设置群内昵称为\"新名\"",
                GroupSystemNotice.render(GroupActivity.Change("g", "", "新名"), { " " }, null))
    }

    @Test fun linksRoundTripAndFindInClickArguments() {
        val room = "123@chatroom"
        val member = "wxid_ab/c d"
        val uri = GroupActivityLinks.uri(room, member)
        assertEquals(GroupActivityLinks.PREFIX + "123%40chatroom/wxid_ab%2Fc%20d", uri)
        assertEquals(room to member, GroupActivityLinks.parse(uri))
        assertEquals(room to member, GroupActivityLinks.parse(uri + "?from=chat"))
        assertNull(GroupActivityLinks.parse("https://example.com"))
        assertNull(GroupActivityLinks.parse(GroupActivityLinks.PREFIX + "no-separator"))
        assertNull(GroupActivityLinks.parse(GroupActivityLinks.PREFIX + "123%40chatroom/"))
        assertNull(GroupActivityLinks.parse(GroupActivityLinks.uri("not-room", member)))
        assertEquals(uri, GroupActivityLinks.find(listOf(null, "plain", uri)))
        assertEquals(uri, GroupActivityLinks.find(listOf(Any(), Holder(1, uri))))
        assertNull(GroupActivityLinks.find(listOf("plain", Holder(1, "weixin://other"))))
    }

    private class Holder(@Suppress("unused") val ignored: Int, @Suppress("unused") private val href: String)

    @Test fun invalidTemplateFieldsCannotBeSavedOrImported() {
        for (bad in listOf("{newName}", "{memberCount}", "{remark}", "{wxid}", "{oldName}", "{date}", "{event}", "a".repeat(501))) {
            assertThrows(IllegalArgumentException::class.java) {
                both.copy(sendTemplates = mapOf(GroupNotice.LEAVE to bad)).save("", "self")
            }
        }
        val raw = both.copy(sendTemplates = mapOf(GroupNotice.RENAME to "{nickname}")).save("", "owner")
        val invalid = raw.replace("{nickname}", "{remark}")
        assertThrows(IllegalArgumentException::class.java) { GroupActivityPolicy.validate(invalid) }
        assertEquals(GroupActivityPolicy(), GroupActivityPolicy.read(invalid, "owner"))
    }
}
