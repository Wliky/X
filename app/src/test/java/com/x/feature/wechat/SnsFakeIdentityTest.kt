package com.x.feature.wechat

import org.junit.Assert.*
import org.junit.Test

class SnsFakeIdentityTest {
    open class ContactFields {
        @JvmField var field_username = ""
        @JvmField var field_nickname = ""
        @JvmField var field_conRemark = ""
    }
    class Contact : ContactFields()
    abstract class AbstractContact : ContactFields()

    @Test fun `合成联系人仅填充内存中的用户名昵称和备注`() {
        val result = SnsFakeIdentity.contact(Contact::class.java, "x_fake_test", "林晨") as Contact
        assertEquals("x_fake_test", result.field_username)
        assertEquals("林晨", result.field_nickname)
        assertEquals("林晨", result.field_conRemark)
        assertSame(result, SnsFakeIdentity.contact(Contact::class.java, "x_fake_test", "林晨"))
    }

    @Test fun `真实用户和未知昵称不伪造联系人`() {
        assertNull(SnsFakeIdentity.contact(Contact::class.java, "wxid_real", "真实用户"))
        assertNull(SnsFakeIdentity.contact(Contact::class.java, "x_fake_test", " "))
        assertNull(SnsFakeIdentity.contact(AbstractContact::class.java, "x_fake_test", "林晨"))
    }

    @Test fun `同一虚构身份的新昵称不复用旧对象`() {
        val old = SnsFakeIdentity.contact(Contact::class.java, "x_fake_rename", "旧昵称") as Contact
        val current = SnsFakeIdentity.contact(Contact::class.java, "x_fake_rename", "新昵称") as Contact
        assertNotSame(old, current)
        assertEquals("新昵称", current.field_nickname)
    }
}
