package com.x.compat

import android.database.Cursor
import com.x.feature.FeatureContext
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/** 朋友圈假人链路取用宿主类的地方。 */
object SnsHostAccess {

    /** 联系人类基类，各版本都不混淆。 */
    private const val CONTACT_BASE = "com.tencent.mm.contact.s"

    /** 联系人存储候选类名。 */
    private val CONTACT_STORAGE_NAMES =
            arrayOf("com.tencent.mm.storage.l4", "com.tencent.mm.storage.j4", "com.tencent.mm.storage.k4")

    /** 存储模块基类候选名，静态字段 mActivateSource 记着最后一次激活的存储。 */
    private val STORAGE_BASE_NAMES = arrayOf("ni5.w", "fi5.w")

    /** 赞行元组工厂候选名：e(username, 显示名, ...) 组装互动区的每一条赞。 */
    private val TUPLE_FACTORY_NAMES = arrayOf("u06.j", "bw5.j", "vv5.j")

    /** 朋友圈数据构建器候选名：F0(...) 拼互动区数据，y(CommentUser, storage) 取名。 */
    private val DATA_BUILDER_NAMES = arrayOf("com.tencent.mm.plugin.sns.data.a1")

    /** 时间线互动区作者名工具候选名。 */
    private val COMMENT_UTIL_NAMES = arrayOf("com.tencent.mm.plugin.sns.ui.widget.t2")

    /** 朋友圈取名门面对应的联系人存储，缺少门面时按整表查询与单条查询签名识别。 */
    fun contactsStorage(loader: ClassLoader?): Class<*>? {
        val facade = snsStorage(loader)
        val types = CONTACT_STORAGE_NAMES.mapNotNull { load(loader, it) }
        return types.firstOrNull { facade != null && facade.isAssignableFrom(it) && hasContactLookup(it) }
                ?: types.firstOrNull(::hasContactQuery)
                ?: types.firstOrNull(::hasContactLookup)
    }

    /** 联系人查询 (String) -> Contact：混淆名逐版本变，只能按签名认。 */
    fun contactLookups(contacts: Class<*>): List<Method> {
        val base = load(contacts.classLoader, CONTACT_BASE) ?: return emptyList()
        return declaredOf(contacts) { method ->
            method.parameterTypes.size == 1 &&
                    method.parameterTypes[0] == String::class.java &&
                    base.isAssignableFrom(method.returnType)
        }
    }

    /** 通讯录取名 (String) -> String；微信这条是静态方法，不能按实例方法筛。 */
    fun nameLookups(contacts: Class<*>): List<Method> =
            declaredOf(contacts, includeStatic = true) { method ->
                method.parameterTypes.size == 1 &&
                        method.parameterTypes[0] == String::class.java &&
                        method.returnType == String::class.java
            }

    /** 沿继承链收集方法，子类同名同签名覆盖父类。 */
    private fun declaredOf(
            type: Class<*>,
            includeStatic: Boolean = false,
            predicate: (Method) -> Boolean
    ): List<Method> {
        val result = ArrayList<Method>()
        val seen = HashSet<String>()
        var current: Class<*>? = type
        while (current != null && current != Any::class.java) {
            for (method in current.declaredMethods) {
                if (method.isBridge || method.isSynthetic) continue
                if (!includeStatic && Modifier.isStatic(method.modifiers)) continue
                if (!predicate(method)) continue
                val key = method.name + "/" + method.parameterTypes.joinToString(",") { it.name }
                if (seen.add(key)) result.add(method)
            }
            current = current.superclass
        }
        return result
    }

    /** 存储模块基类，静态字段 mActivateSource 记着最后一次激活的存储。 */
    fun storageBase(loader: ClassLoader?): Class<*>? =
            firstMatching(loader, STORAGE_BASE_NAMES) { type -> hasActivateSource(type) }

    /** 赞行元组工厂，按递增参数数的元组构造方法识别。 */
    fun likeTuple(loader: ClassLoader?): Class<*>? =
            firstMatching(loader, TUPLE_FACTORY_NAMES) { type -> isTupleFactory(type) }

    /** 朋友圈数据构建器，靠 y(CommentUser, storage) 取名方法识别。 */
    fun dataBuilder(loader: ClassLoader?): Class<*>? =
            firstMatching(loader, DATA_BUILDER_NAMES) { type -> hasNameOfUser(type) }

    /** 时间线互动区的作者名工具。 */
    fun commentUtil(loader: ClassLoader?): Class<*>? =
            firstMatching(loader, COMMENT_UTIL_NAMES) { type -> hasCommentName(type) }

    /** SnsInfo 存储门面，直接取 dataBuilder.y(CommentUser, storage) 的第二个参数类型。 */
    fun snsStorage(loader: ClassLoader?): Class<*>? {
        val builder = dataBuilder(loader) ?: return null
        for (method in builder.declaredMethods) {
            if (method.isBridge || method.isSynthetic) continue
            if (method.name != "y") continue
            if (method.parameterTypes.size != 2) continue
            if (method.returnType != String::class.java) continue
            return method.parameterTypes[1]
        }
        return null
    }

    /** 整表查询口：{@code Q()} 返回好友列表，{@code W(列名, 条件, 分组, 参数)} 查联系人表。 */
    private fun hasContactQuery(type: Class<*>): Boolean {
        var listEntry = false
        var tableQuery = false
        for (method in type.declaredMethods) {
            if (method.isBridge || method.isSynthetic) continue
            if (method.name == "Q" && method.parameterTypes.isEmpty()) {
                listEntry = true
                continue
            }
            if (method.name == "W" && method.parameterTypes.size == 4 &&
                    method.parameterTypes[0] == Array<String>::class.java &&
                    method.parameterTypes[1] == String::class.java &&
                    method.parameterTypes[2] == String::class.java &&
                    List::class.java.isAssignableFrom(method.parameterTypes[3])) {
                tableQuery = true
            }
        }
        return listEntry && tableQuery
    }

    private fun hasContactLookup(type: Class<*>): Boolean = contactLookups(type).isNotEmpty()

    private fun hasActivateSource(type: Class<*>): Boolean {
        for (field in type.declaredFields) {
            if (field.name == "mActivateSource") return true
        }
        return false
    }

    private fun isTupleFactory(type: Class<*>): Boolean {
        for (method in type.declaredMethods) {
            if (method.isBridge || method.isSynthetic) continue
            if (method.name != "e" || method.parameterTypes.size != 4) continue
            if (method.returnType == Void.TYPE) continue
            if (method.parameterTypes.any { it != Any::class.java }) continue
            return true
        }
        return false
    }

    private fun hasNameOfUser(type: Class<*>): Boolean {
        for (method in type.declaredMethods) {
            if (method.name != "y" || method.parameterTypes.size != 2) continue
            if (method.returnType == String::class.java) return true
        }
        return false
    }

    private fun hasCommentName(type: Class<*>): Boolean {
        for (method in type.declaredMethods) {
            if (method.name != "e" || method.parameterTypes.size != 1) continue
            if (method.returnType == String::class.java) return true
        }
        return false
    }

    private fun firstMatching(
            loader: ClassLoader?,
            names: Array<String>,
            predicate: (Class<*>) -> Boolean
    ): Class<*>? {
        for (name in names) {
            val type = load(loader, name) ?: continue
            if (predicate(type)) return type
        }
        return null
    }

    private fun load(loader: ClassLoader?, name: String): Class<*>? {
        if (loader == null) return null
        return try {
            Class.forName(name, false, loader)
        } catch (_: Throwable) {
            null
        }
    }
}

/** 朋友圈存储层的反射目标集合。 */
class SnsStorageTargets(
        /** delete(long)Z：物理删除入口，也是存储层类的来源。 */
        val delete: Method?,
        /** (long) -> SnsInfo：删除前取原行，用来判断是否真的从「可见」变「删除」。 */
        val snapshot: Method?,
        /** (long, SnsInfo)Z：整条写回。 */
        val updates: List<Method>,
        /** (SnsInfo)Z：REPLACE 式覆盖写入。 */
        val replaces: List<Method>,
        /** 清位 UPDATE 入口。 */
        val filterUpdates: List<Method>,
        /** 主列表 Cursor 查询 (String,int,int)Cursor。 */
        val timelineCursors: List<Method>,
        /** 设置页「清理朋友圈缓存」。 */
        val cleanDbExpire: Method?
) {

    /** 拿到存储层的物理删除入口才算可用。 */
    fun usable(): Boolean = delete != null

    companion object {

        private val EMPTY = SnsStorageTargets(
                null, null, emptyList(), emptyList(), emptyList(), emptyList(), null
        )

        /** 按 delete(J) 的声明类派生存储层目标。 */
        fun of(context: FeatureContext): SnsStorageTargets {
            val delete = context.target("sns_delete") ?: return EMPTY
            val owner = delete.declaringClass
            return SnsStorageTargets(
                    delete,
                    snapshotMethod(owner),
                    updateMethods(owner),
                    replaceMethods(owner),
                    context.targetList("sns_filter_update"),
                    declaredMatching(owner) { method ->
                        val params = method.parameterTypes
                        params.size == 3 &&
                                params[0] == String::class.java &&
                                params[1] == java.lang.Integer.TYPE &&
                                params[2] == java.lang.Integer.TYPE &&
                                Cursor::class.java.isAssignableFrom(method.returnType)
                    },
                    context.target("sns_clean_db_expire")
            )
        }

        internal fun snapshotMethod(owner: Class<*>): Method? {
            val found = declaredMatching(owner) { method ->
                method.parameterTypes.size == 1 &&
                        method.parameterTypes[0] == java.lang.Long.TYPE &&
                        !method.returnType.isPrimitive &&
                        method.returnType.name != "void"
            }
            return if (found.size == 1) found[0] else null
        }

        internal fun updateMethods(owner: Class<*>): List<Method> = declaredMatching(owner) { method ->
            method.parameterTypes.size == 2 &&
                    method.parameterTypes[0] == java.lang.Long.TYPE &&
                    !method.parameterTypes[1].isPrimitive &&
                    method.returnType == java.lang.Boolean.TYPE
        }

        internal fun replaceMethods(owner: Class<*>): List<Method> = declaredMatching(owner) { method ->
            method.parameterTypes.size == 1 &&
                    !method.parameterTypes[0].isPrimitive &&
                    method.parameterTypes[0].name.contains("SnsInfo") &&
                    method.returnType == java.lang.Boolean.TYPE
        }

        internal fun declaredMatching(
                owner: Class<*>,
                predicate: (Method) -> Boolean
        ): List<Method> {
            val result = ArrayList<Method>()
            for (method in owner.declaredMethods) {
                if (method.isBridge || method.isSynthetic) continue
                if (!predicate(method)) continue
                try {
                    method.isAccessible = true
                } catch (_: Throwable) {
                    continue
                }
                result.add(method)
            }
            return result
        }
    }
}
