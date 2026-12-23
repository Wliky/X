package com.x.feature.wechat

import com.x.diagnostics.MemoryPreferences
import com.x.feature.FeatureContext
import com.x.hook.HookManager
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Proxy
import org.junit.Assert.*
import org.junit.Test

class SnsFakeSelectionTest {
    private class ContactsSetup {
        val db = HostAiReadTest.Database()
        var owner = "self"
        val api: HostWriteApi
        init {
            val framework = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(XposedInterface::class.java)) { _, _, _ ->
                error("不安装钩子")
            } as XposedInterface
            val context = FeatureContext(HookManager(framework, "test"), FakeConfig(), mapOf(
                    "message_identity" to listOf(HostAiReadTest.Storage::class.java.getDeclaredMethod("identity", String::class.java, java.lang.Long.TYPE)),
                    "ai_contact_exclusions" to listOf(HostAiReadTest.NativeContacts::class.java.getDeclaredMethod("excluded")),
                    "ai_contact_invisible" to listOf(HostAiReadTest.NativeContacts::class.java.getDeclaredMethod("invisible", String::class.java)),
                    "display_name" to listOf(HostAiReadTest.NativeNames::class.java.getDeclaredMethod("display", String::class.java, String::class.java))
            ), javaClass.classLoader!!)
            val storage = HostAiReadTest.Storage(db)
            api = HostWriteApi(context, { storage }, { owner })
        }
    }

    @Test fun `朋友圈好友池共用通讯录查询与宿主取名但不返回群聊`() {
        val s = ContactsSetup()
        s.db.conversations = listOf(
                listOf("named", "旧名字", 3, 0, 0), listOf("friend", "好友", 3, 0, 0),
                listOf("room@chatroom", "群聊", 3, 0, 0), listOf("self", "本人", 3, 0, 0),
                listOf("native_helper", "系统助手", 3, 0, 0), listOf("filehelper", "文件助手", 3, 0, 0),
                listOf("hidden_friend", "不可见", 3, 0, 0), listOf("nonfriend", "陌生人", 0, 0, 0),
                listOf("deleted", "已删除", 3, 0, 1), listOf("verified", "认证", 3, 8, 0),
                listOf("blocked", "屏蔽", 3 or 8, 0, 0), listOf("invisible", "隐藏", 3 or 32, 0, 0),
                listOf("bad id", "无效身份", 3, 0, 0), listOf("gh_official", "公众号", 3, 0, 0))
        val shared = s.api.aiConversations("self", contacts = true)
        assertEquals(setOf("named", "friend", "room@chatroom"), shared.map { it.id }.toSet())
        val friends = SnsFakeContacts.load(s.api, "self")
        assertEquals(shared.filterNot { it.group }.map { listOf(it.id, it.name) }, friends.map { it.toList() })
        assertEquals("备注 名称", friends.single { it[0] == "named" }[1])
        assertTrue(s.db.lastSql.contains("UNION SELECT username FROM rcontact"))
    }

    @Test fun `好友池每次从当前账号读取不复用旧缓存`() {
        val s = ContactsSetup()
        s.db.conversations = listOf(listOf("alice", "甲", 3, 0, 0))
        assertEquals(listOf("alice"), SnsFakeContacts.load(s.api, "self").map { it[0] })
        s.db.conversations = listOf(listOf("bob", "乙", 3, 0, 0))
        assertEquals(listOf("bob"), SnsFakeContacts.load(s.api, "self").map { it[0] })
        s.owner = "other"
        s.db.conversations = listOf(listOf("self", "原账号好友", 3, 0, 0), listOf("other", "本人", 3, 0, 0))
        assertEquals(listOf("self"), SnsFakeContacts.load(s.api, "other").map { it[0] })
    }

    @Test fun `好友池拒绝读取前或读取中切换账号且不查询空账号`() {
        val s = ContactsSetup()
        assertTrue(SnsFakeContacts.load(s.api, "").isEmpty())
        assertEquals("", s.db.lastSql)
        assertThrows(IllegalArgumentException::class.java) { SnsFakeContacts.load(s.api, "other") }
        s.db.conversations = listOf(listOf("alice", "甲", 3, 0, 0))
        s.db.afterRead = { s.owner = "other" }
        assertThrows(IllegalStateException::class.java) { SnsFakeContacts.load(s.api, "self") }
    }
    @Test fun `重建选择器后按账号动态和互动类型保留完整多选`() {
        val stores = HashMap<String, MemoryPreferences>()
        fun selection() = SnsFakeSelection { stores.getOrPut(it) { MemoryPreferences() } }
        assertTrue(selection().write("account-a", "moment-1", true, setOf("alice", "bob")))
        assertEquals(setOf("alice", "bob"), selection().read("account-a", "moment-1", true))
        assertTrue(selection().read("account-b", "moment-1", true).isEmpty())
        assertTrue(selection().read("account-a", "moment-2", true).isEmpty())
        assertTrue(selection().read("account-a", "moment-1", false).isEmpty())
        assertTrue(selection().write("account-a", "moment-1", true, setOf("bob")))
        assertEquals(setOf("bob"), selection().read("account-a", "moment-1", true))
        assertTrue(selection().write("account-a", "moment-1", true, emptySet()))
        assertTrue(selection().read("account-a", "moment-1", true).isEmpty())
    }

    @Test fun `选择上限为100且不持久化群聊虚构和空身份`() {
        val selection = SnsFakeSelection { MemoryPreferences() }
        assertFalse(selection.write("", "moment", true, setOf("alice")))
        assertTrue(selection.read("", "moment", true).isEmpty())
        val preferences = MemoryPreferences()
        val store = SnsFakeSelection { preferences }
        val ids = (1..150).mapTo(linkedSetOf()) { "friend-$it" }
        store.write("account", "moment", false, linkedSetOf("", "group@chatroom", "x_fake_alice") + ids)
        assertEquals(ids.take(100).toSet(), store.read("account", "moment", false))
    }
}
