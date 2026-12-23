package com.x.compat

import android.content.Context
import java.lang.reflect.Method
import org.junit.Assert.*
import org.junit.Test

@Suppress("UNUSED_PARAMETER")
class SnsCommentAccessTest {
    class Info
    class SnsObject
    class TableMetadata
    class Node
    class UiBinder
    class ContactStorage
    class UiModel
    class ImproveModel {
        fun snsInfo(): Info = Info()
        fun snsObject(): SnsObject = SnsObject()
        fun other(): String = ""
        companion object {
            @JvmStatic fun staticObject(): SnsObject = SnsObject()
        }
    }

    object Readers {
        @JvmStatic fun cached(info: Info): SnsObject = SnsObject()
        @JvmStatic fun merged(info: Info): SnsObject = SnsObject()
        @JvmStatic fun getDBInfo(): TableMetadata = TableMetadata()
        @JvmStatic fun unrelated(value: String): SnsObject = SnsObject()
        fun instance(info: Info): SnsObject = SnsObject()
    }

    object Formatters {
        @JvmStatic fun valid(context: Context, node: Node, binder: UiBinder, type: Int,
                             author: String, style: Int, first: Boolean, second: Boolean, info: Info): CharSequence = ""
        @JvmStatic fun wrongFlag(context: Context, node: Node, binder: UiBinder, type: Int,
                                 author: String, style: Int, first: Int, second: Boolean, info: Info): CharSequence = ""
        @JvmStatic fun wrongNode(context: Context, node: String, binder: UiBinder, type: Int,
                                 author: String, style: Int, first: Boolean, second: Boolean, info: Info): CharSequence = ""
        fun instance(context: Context, node: Node, binder: UiBinder, type: Int,
                     author: String, style: Int, first: Boolean, second: Boolean, info: Info): CharSequence = ""
    }

    object Bindings {
        @JvmStatic fun valid(info: Info, obj: SnsObject, context: Context, ui: UiBinder, flag: Boolean,
                             storage: ContactStorage, author: String, a: Map<*, *>, b: Map<*, *>, c: List<*>): UiModel = UiModel()
        @JvmStatic fun wrongObject(info: Info, obj: TableMetadata, context: Context, ui: UiBinder, flag: Boolean,
                                   storage: ContactStorage, author: String, a: Map<*, *>, b: Map<*, *>, c: List<*>): UiModel = UiModel()
        @JvmStatic fun validDeletion(snsId: Long, commentId: Long, type: Int): Boolean = true
        @JvmStatic fun wrongDeletion(snsId: Long, commentId: Int, type: Int): Boolean = true
        @JvmStatic fun noSuccess(snsId: Long, commentId: Long, type: Int) {}
    }

    private fun method(type: Class<*>, name: String): Method = type.declaredMethods.single { it.name == name }

    @Test fun metadataGetterIsNeverTreatedAsCommentReaderAndBothCachePathsAreDerived() {
        val methods = SnsCommentAccess.readerMethods(method(Readers::class.java, "cached"), Info::class.java, SnsObject::class.java)
        assertEquals(setOf("cached", "merged"), methods.map { it.name }.toSet())
        for (name in listOf("getDBInfo", "unrelated", "instance")) {
            assertTrue(SnsCommentAccess.readerMethods(method(Readers::class.java, name),
                    Info::class.java, SnsObject::class.java).isEmpty())
        }
    }

    @Test fun formatterRequiresExactHostShapeWithoutObfuscatedNodeOrBinderNames() {
        assertTrue(SnsCommentAccess.isFormatter(method(Formatters::class.java, "valid"), Node::class.java, Info::class.java))
        for (name in listOf("wrongFlag", "wrongNode", "instance")) {
            assertFalse(SnsCommentAccess.isFormatter(method(Formatters::class.java, name), Node::class.java, Info::class.java))
        }
    }

    @Test fun listBindingAndDeletionSignaturesAreNarrow() {
        assertTrue(SnsCommentAccess.isBinding(method(Bindings::class.java, "valid"), Info::class.java, SnsObject::class.java))
        assertFalse(SnsCommentAccess.isBinding(method(Bindings::class.java, "wrongObject"), Info::class.java, SnsObject::class.java))
        assertTrue(SnsCommentAccess.isDeletion(method(Bindings::class.java, "validDeletion")))
        for (name in listOf("wrongDeletion", "noSuccess")) {
            assertFalse(SnsCommentAccess.isDeletion(method(Bindings::class.java, name)))
        }
    }

    @Test fun improveReaderNeedsInstanceNoArgSnsObjectAndSameClassInfoGetter() {
        assertTrue(SnsCommentAccess.isImproveReader(method(ImproveModel::class.java, "snsObject"), SnsObject::class.java))
        assertFalse(SnsCommentAccess.isImproveReader(method(ImproveModel::class.java, "staticObject"), SnsObject::class.java))
        assertFalse(SnsCommentAccess.isImproveReader(method(ImproveModel::class.java, "snsInfo"), SnsObject::class.java))
        assertFalse(SnsCommentAccess.isImproveReader(method(Readers::class.java, "cached"), SnsObject::class.java))
        assertEquals("snsInfo", SnsCommentAccess.infoGetter(ImproveModel::class.java, Info::class.java)?.name)
        assertNull(SnsCommentAccess.infoGetter(Readers::class.java, Info::class.java))
    }
}
