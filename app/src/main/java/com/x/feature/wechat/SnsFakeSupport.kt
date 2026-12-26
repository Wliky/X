package com.x.feature.wechat

import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.os.Handler
import android.os.Looper
import android.database.Cursor
import android.view.View
import android.view.ViewGroup
import android.view.ViewParent
import android.widget.AbsListView
import com.x.compat.SnsHostAccess
import com.x.compat.SnsStorageTargets
import com.x.config.XConfig
import com.x.config.XSettings
import com.x.core.XLog
import com.x.diagnostics.FeatureCapability
import com.x.feature.FeatureContext
import com.x.host.XActivity
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.lang.ref.WeakReference

/** 朋友圈伪互动的公共底座：定位长按菜单、解析当前动态、把伪造节点写回 SnsObject。 */
internal object SnsFakeSupport {

    const val FEATURE_LIKE = "fake_sns_like"
    const val FEATURE_COMMENT = "fake_sns_comment"
    const val FEATURE_FORWARD = "fake_sns_forward"
    private val FAKE_FEATURES = listOf(FEATURE_LIKE, FEATURE_COMMENT, FEATURE_FORWARD)

    const val MENU_LIKE_ID = 0x584E464C
    const val MENU_COMMENT_ID = 0x584E4643
    const val MENU_FORWARD_ID = 0x584E4646
    const val TITLE_LIKE = "伪集赞"
    const val TITLE_COMMENT = "伪评论"
    const val TITLE_FORWARD = "转发"

    private const val TAG = "X/SnsFake"
    private const val SNS_INFO = "com.tencent.mm.plugin.sns.storage.SnsInfo"
    private const val SNS_OBJECT = "com.tencent.mm.protocal.protobuf.SnsObject"
    private const val TIMELINE = "com.tencent.mm.protocal.protobuf.TimeLineObject"

    /** improve 版朋友圈列表的数据容器。 */
    private const val MVVM_LIST = "com.tencent.mm.plugin.mvvmlist.MvvmList"

    /** 在 adapter 对象图里找 MvvmList 时最多访问的节点数。 */
    private const val SEARCH_LIMIT = 4_000

    /** 长按菜单指向的动态。 */
    class Target(
            val snsId: String,
            val snsInfo: Any?,
            anchor: View?,
            activity: Activity?
    ) {
        private val view = WeakReference(anchor)
        private val owner = WeakReference(activity)
        val anchor: View? get() = view.get()
        val activity: Activity? get() = owner.get()
    }

    private val INSTALLED = AtomicBoolean()
    private val LAST_TARGET = MenuSnapshot<Target>()
    private val menuMain by lazy { Handler(Looper.getMainLooper()) }
    private val menuDispatch = SnsMenuDispatch<Target>(
            post = { action -> check(menuMain.post { action() }) { "朋友圈页面无法处理菜单操作" } },
            open = ::onMenuClicked,
            onFailure = ::menuFailure
    )

    /** 回写缓存可能间接再触发 convertFrom，重入时只改字节不再回写。 */
    private val PUBLISHING = object : ThreadLocal<Boolean>() {
        override fun initialValue(): Boolean = false
    }

    @Volatile
    private var loader: ClassLoader? = null

    @Volatile
    private var context: FeatureContext? = null

    /** 点赞 / 评论节点的真实类型，从 SnsObject 列表字段的泛型签名里取。 */
    @Volatile
    private var likeNodeClass: Class<*>? = null

    @Volatile
    private var commentNodeClass: Class<*>? = null

    @Volatile
    private var snapshotMethod: Method? = null

    @Volatile
    private var updateMethods: List<Method> = Collections.emptyList()

    /** (SnsInfo)Z 覆盖写回。 */
    @Volatile
    private var replaceMethods: List<Method> = Collections.emptyList()

    @Volatile
    private var mvvmRefreshMethods: List<Method> = Collections.emptyList()

    @Volatile
    private var mvvmClass: Class<*>? = null

    @Volatile
    private var storage: Any? = null

    /** ContactsStorage，假人取名钩子的实例缓存。 */
    @Volatile
    private var contactsStorage: Any? = null

    /** snsId → 最近一次从游标里读到的 attrBuf 原始字节。 */
    private val RAW_CACHE = ConcurrentHashMap<String, ByteArray>()

    /** 安装菜单、存储、取名与重注入钩子。 */
    fun install(featureContext: FeatureContext) {
        featureContext.hooks.shared("wechat.sns_fake") { installShared(featureContext.withHooks(it)) }
    }

    private fun installShared(featureContext: FeatureContext) {
        if (!INSTALLED.compareAndSet(false, true)) return
        featureContext.hooks.onRollback {
            INSTALLED.set(false)
            LAST_TARGET.capture(null)
            menuDispatch.clear()
            SnsForwardRuntime.cancelAll()
        }
        context = featureContext
        loader = featureContext.loader

        val targets = SnsStorageTargets.of(featureContext)
        snapshotMethod = accessible(targets.snapshot)
        updateMethods = targets.updates
        replaceMethods = targets.replaces
        hookStorageConstructors(featureContext, targets)
        hookContactStorage(featureContext)
        XLog.d(TAG, "联系人存储：" + if (contactsStorage() == null) "等构造器钩子" else "已就绪")
        val snsObjectClass = loadClass(SNS_OBJECT)
        val fallbackNode = loadClass("com.tencent.mm.plugin.sns.ui.SnsCommentFooter")
                ?.methods?.firstOrNull { it.name == "getCommentInfo" && it.parameterCount == 0 }?.returnType
        likeNodeClass = nodeClassOf(snsObjectClass, "LikeUserList") ?: fallbackNode
        commentNodeClass = nodeClassOf(snsObjectClass, "CommentUserList") ?: fallbackNode
        hookFakeContactNames(featureContext)
        hookRecordLoad(featureContext)
        mvvmClass = loadClass(MVVM_LIST)
        mvvmRefreshMethods = featureContext.targetList("sns_mvvm_refresh")

        val createMethods = featureContext.targetList("sns_menu_create")
        val clickMethods = SnsSupport.menuClicks(featureContext)

        var hookedCreate = 0
        for (method in createMethods) {
            val handle = featureContext.hooks.hook(
                    method,
                    XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        try {
                            onMenuCreated(chain.args, chain.thisObject)
                        } catch (throwable: Throwable) {
                            XLog.w(TAG, "朋友圈菜单追加失败：${XLog.errorType(throwable)}")
                        }
                        result
                    },
                    "x.fake_sns.menu_create"
            )
            if (handle != null) hookedCreate++
        }
        var hookedClick = 0
        for (method in clickMethods) {
            val handle = featureContext.hooks.hook(
                    method,
                    XposedInterface.Hooker { chain ->
                        menuDispatch.run(
                                chain.args.firstOrNull { it is android.view.MenuItem },
                                MenuSupport.itemId(chain.args) ?: 0,
                                fallback = LAST_TARGET::current,
                                proceed = { chain.proceed() }
                        )
                    },
                    "x.fake_sns.menu_click"
            )
            if (handle != null) hookedClick++
        }

        if (hookedCreate == 0 || hookedClick == 0) {
            XLog.w(
                    TAG,
                    "朋友圈长按菜单锚点未命中（创建${hookedCreate}个/点击${hookedClick}个）"
            )
            for (id in FAKE_FEATURES) {
                FeatureCapability.runtimeFailure(id, "朋友圈长按菜单锚点未命中", required = true)
            }
        } else {
            for (id in FAKE_FEATURES) FeatureCapability.clearRuntime(id, "朋友圈长按菜单锚点")
        }
        XLog.i(
                TAG,
                "朋友圈伪互动已安装：创建=$hookedCreate 个，点击=$hookedClick 个" +
                        "，点赞节点=" + (likeNodeClass?.name ?: "未找到") +
                        "，评论节点=" + (commentNodeClass?.name ?: "未找到") +
                        "，存储实例=" + if (storage == null) "未就绪" else "已就绪"
        )
    }

    private fun nodeClassOf(owner: Class<*>?, fieldName: String): Class<*>? {
        if (owner == null) return null
        var current: Class<*>? = owner
        while (current != null && current != Any::class.java) {
            try {
                val field: Field = current.getDeclaredField(fieldName)
                val generic = field.genericType
                if (generic !is ParameterizedType) return null
                val args = generic.actualTypeArguments
                if (args.isNotEmpty() && args[0] is Class<*>) return args[0] as Class<*>
                return null
            } catch (_: Throwable) {
                current = current.superclass
            }
        }
        return null
    }

    private fun hookStorageConstructors(
            featureContext: FeatureContext,
            targets: SnsStorageTargets
    ) {
        val snapshot = targets.snapshot ?: return
        val storageClass = snapshot.declaringClass
        for (constructor: Constructor<*> in storageClass.declaredConstructors) {
            featureContext.hooks.hook(
                    constructor,
                    XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        storage = chain.thisObject
                        result
                    },
                    "x.fake_sns.storage_ctor"
            )
        }
        try {
            featureContext.hooks.hook(
                    snapshot,
                    XposedInterface.Hooker { chain ->
                        storage = chain.thisObject
                        chain.proceed()
                    },
                    "x.fake_sns.storage_call"
            )
        } catch (throwable: Throwable) {
            XLog.w(TAG, "存储层查询钩子安装失败：${XLog.errorType(throwable)}")
        }
        XLog.i(TAG, "存储层类：${storageClass.name}")
    }

    /** 联系人存储：优先读静态 mActivateSource，取不到时用构造器钩子缓存的实例。 */
    fun contactsStorage(): Any? {
        val cached = contactsStorage
        if (cached != null) return cached
        return try {
            val base = SnsHostAccess.storageBase(loader) ?: return null
            val field = base.getDeclaredField("mActivateSource")
            if (!Modifier.isStatic(field.modifiers)) {
                XLog.i(TAG, "mActivateSource 是实例字段，跳过静态探测")
                return null
            }
            field.isAccessible = true
            val holder = field.get(null)
            if (holder == null) {
                XLog.w(TAG, "mActivateSource 为空")
                return null
            }
            val result = contactStorageOf(holder)
            XLog.i(TAG, "mActivateSource=${holder.javaClass.name} Fj=${if (result == null) "不匹配" else "命中"}")
            if (result != null) contactsStorage = result
            result
        } catch (throwable: Throwable) {
            XLog.w(TAG, "mActivateSource 探测失败：${XLog.errorType(throwable)}")
            null
        }
    }

    private fun contactStorageOf(holder: Any): Any? {
        val expected = SnsHostAccess.contactsStorage(loader) ?: return null
        return try {
            val getter = holder.javaClass.getDeclaredMethod("Fj")
            getter.isAccessible = true
            val value = getter.invoke(holder)
            if (value != null && expected.isInstance(value)) value else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun hookContactStorage(featureContext: FeatureContext) {
        val contacts = SnsHostAccess.contactsStorage(loader) ?: return
        for (constructor: Constructor<*> in contacts.declaredConstructors) {
            featureContext.hooks.hook(
                    constructor,
                    XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        contactsStorage = chain.thisObject
                        result
                    },
                    "x.fake_sns.contacts_ctor"
            )
        }
    }

    /** 通讯录取名 Hook：假人 id 直接回答账本里的昵称。 */
    private fun hookFakeContactNames(featureContext: FeatureContext) {
        val contacts = SnsHostAccess.contactsStorage(loader)
        if (contacts == null) {
            XLog.w(TAG, "联系人存储类没找到，假人取名跳过")
            hookSnsCommentName(featureContext)
            hookLikeUserNames(featureContext)
            return
        }
        val remember: (Any?) -> Unit = { owner ->
            if (owner != null && contactsStorage == null && contacts.isInstance(owner)) {
                contactsStorage = owner
            }
        }
        var names = 0
        for (method in SnsHostAccess.nameLookups(contacts)) {
            val handle = featureContext.hooks.hook(
                    method,
                    XposedInterface.Hooker { chain ->
                        remember(chain.thisObject)
                        val result = chain.proceed()
                        val args = chain.args
                        if (args.size != 1 || args[0] !is String) return@Hooker result
                        val fake = SnsFakeStore.fakeName(hostContext(), args[0] as String)
                        if (fake != null) fake else result
                    },
                    "x.fake_sns.contact_name"
            )
            if (handle != null) {
                names++
                XLog.i(TAG, "取名方法：${method.name}")
            }
        }
        var lookups = 0
        for (method in SnsHostAccess.contactLookups(contacts)) {
            try {
                val handle = featureContext.hooks.hook(
                        method,
                        XposedInterface.Hooker { chain ->
                            remember(chain.thisObject)
                            val args = chain.args
                            val username = args.singleOrNull() as? String
                            val name = SnsFakeStore.fakeName(hostContext(), username)
                            if (username != null && name != null) {
                                SnsFakeIdentity.contact(method.returnType, username, name)?.let { return@Hooker it }
                            }
                            chain.proceed()
                        },
                        "x.fake_sns.contact_lookup"
                )
                if (handle != null) {
                    lookups++
                    XLog.i(TAG, "联系人查询方法：${method.name}")
                }
            } catch (throwable: Throwable) {
                XLog.w(TAG, "联系人查询 Hook 失败 ${method.name}: ${XLog.errorType(throwable)}")
            }
        }
        XLog.i(
                TAG,
                "假人取名 Hook 安装 ${names + lookups} 个（取名=$names 查询=$lookups）"
        )
        hookSnsCommentName(featureContext)
        hookLikeUserNames(featureContext)
    }

    /** 点赞行显示名：元组工厂里把「显示名 == username」的假人换成账本昵称。 */
    private fun hookLikeUserNames(featureContext: FeatureContext) {
        val tupleBase = featureContext.targetClass("sns_like_tuple") ?: SnsHostAccess.likeTuple(loader)
        if (tupleBase == null) {
            XLog.w(TAG, "赞行名字 Hook 跳过：元组类没找到")
            return
        }
        try {
            val tuple = tupleBase.getDeclaredMethod(
                    "e", Any::class.java, Any::class.java, Any::class.java, Any::class.java
            )
            tuple.isAccessible = true
            val handle = featureContext.hooks.hook(
                    tuple,
                    XposedInterface.Hooker { chain ->
                        val args = chain.args
                        if (args.size == 4 && args[0] is String) {
                            val username = args[0] as String
                            if (SnsFakePersonas.isFake(username)) {
                                val fake = SnsFakeStore.fakeName(hostContext(), username)
                                if (fake != null) {
                                    val patched = args.toTypedArray()
                                    patched[1] = fake
                                    return@Hooker chain.proceed(patched)
                                }
                            }
                        }
                        chain.proceed()
                    },
                    "x.fake_sns.like_tuple"
            )
            if (handle != null) XLog.d(TAG, "赞行元组 Hook 安装成功")
        } catch (throwable: Throwable) {
            XLog.w(TAG, "赞行元组 Hook 失败：${XLog.errorType(throwable)}")
        }
        hookLikeDisplayInfo(featureContext, tupleBase)
    }

    /** 另一条路：a1 返回的互动区数据就地改一遍，目标方法按参数形状匹配。 */
    private fun hookLikeDisplayInfo(featureContext: FeatureContext, tupleBase: Class<*>) {
        val builder = SnsHostAccess.dataBuilder(loader)
        if (builder == null) {
            XLog.w(TAG, "赞行名字 Hook 跳过：a1 没找到")
            return
        }
        val matches = builder.declaredMethods.filter { method ->
            method.parameterCount == 10 &&
                    method.returnType != Void.TYPE &&
                    method.parameterTypes[2] == Context::class.java &&
                    method.parameterTypes[4] == java.lang.Boolean.TYPE
        }
        val target = matches.singleOrNull()
        if (target == null) {
            XLog.w(TAG, "赞行名字 Hook 跳过：形状匹配 ${matches.size} 个候选")
            return
        }
        target.isAccessible = true
        try {
            val handle = featureContext.hooks.hook(
                    target,
                    XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        try {
                            patchLikeNames(result, tupleBase)
                        } catch (throwable: Throwable) {
                            XLog.w(TAG, "赞行名字改写失败：${XLog.errorType(throwable)}")
                        }
                        result
                    },
                    "x.fake_sns.like_names"
            )
            if (handle != null) XLog.d(TAG, "赞行数据 Hook 安装成功")
        } catch (throwable: Throwable) {
            XLog.w(TAG, "赞行数据 Hook 失败：${XLog.errorType(throwable)}")
        }
    }

    /** 遍历互动区数据里的赞元组，把「显示名 == username」的假人替换成账本昵称。 */
    private fun patchLikeNames(displayInfo: Any?, tupleBase: Class<*>) {
        if (displayInfo == null) return
        val tuples = readField(displayInfo, "U") ?: return
        val count = tuples.javaClass.getMethod("b")
        val get = tuples.javaClass.getMethod("a", java.lang.Integer.TYPE)
        val values = tupleBase.getDeclaredField("a")
        values.isAccessible = true
        val size = (count.invoke(tuples) as Number).toInt()
        for (index in 0 until size) {
            val tuple = get.invoke(tuples, index)
            if (tuple == null || !tupleBase.isInstance(tuple)) continue
            val value = values.get(tuple)
            if (value !is Array<*>) continue
            @Suppress("UNCHECKED_CAST")
            val parts = value as Array<Any?>
            if (parts.size < 2 || parts[0] !is String) continue
            val username = parts[0] as String
            val fake = SnsFakeStore.fakeName(hostContext(), username)
            if (fake != null) {
                parts[1] = fake
            }
        }
    }

    /** 评论行显示名：a1.y(CommentUser, storage) 与互动区作者名工具 e(节点)。 */
    private fun hookSnsCommentName(featureContext: FeatureContext) {
        val node = likeNodeClass
        if (node == null) {
            XLog.w(TAG, "评论行名字 Hook 跳过：节点类还没加载")
            return
        }
        val storageClass = SnsHostAccess.snsStorage(loader)
        val adapter = SnsHostAccess.dataBuilder(loader)
        if (storageClass == null || adapter == null) {
            XLog.w(TAG, "评论行名字 Hook 跳过：类没找到")
            return
        }
        try {
            val method = adapter.getDeclaredMethod("y", node, storageClass)
            method.isAccessible = true
            val handle = featureContext.hooks.hook(
                    method,
                    XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        val args = chain.args
                        if (args.isEmpty() || args[0] == null) return@Hooker result
                        val username = SnsFakeCodec.username(args[0]!!)
                        val fake = SnsFakeStore.fakeName(hostContext(), username)
                        if (fake != null) {
                            return@Hooker fake
                        }
                        result
                    },
                    "x.fake_sns.comment_name"
            )
            if (handle != null) XLog.d(TAG, "评论行名字 Hook 安装成功")
        } catch (throwable: Throwable) {
            XLog.w(TAG, "评论行名字 Hook 失败：${XLog.errorType(throwable)}")
        }
        val commentUtil = SnsHostAccess.commentUtil(loader) ?: return
        try {
            val method = commentUtil.getDeclaredMethod("e", node)
            method.isAccessible = true
            val handle = featureContext.hooks.hook(
                    method,
                    XposedInterface.Hooker { chain ->
                        val result = chain.proceed()
                        val args = chain.args
                        if (args.isEmpty() || args[0] == null) return@Hooker result
                        val username = SnsFakeCodec.username(args[0]!!)
                        val fake = SnsFakeStore.fakeName(hostContext(), username)
                        if (fake != null) {
                            return@Hooker fake
                        }
                        result
                    },
                    "x.fake_sns.comment_name_util"
            )
            if (handle != null) XLog.d(TAG, "互动区作者名 Hook 安装成功")
        } catch (throwable: Throwable) {
            XLog.w(TAG, "互动区作者名 Hook 失败：${XLog.errorType(throwable)}")
        }
    }

    /** 菜单构建完再追加。 */
    private fun onMenuCreated(args: List<Any?>, owner: Any?) {
        val like = enabled(FEATURE_LIKE)
        val comment = enabled(FEATURE_COMMENT)
        val forward = enabled(FEATURE_FORWARD)
        if (!like && !comment && !forward) return
        LAST_TARGET.capture(null)
        val menu = MenuSupport.menuOf(args) ?: return
        val anchor = MenuSupport.viewOf(args)
        val info = findByClass(anchor, owner, args, SNS_INFO)
        var snsId = if (info != null) unsigned(readLong(info, "field_snsId")) else ""
        if (snsId.isEmpty()) {
            val timeline = findByClass(anchor, owner, args, TIMELINE)
            snsId = if (timeline == null) "" else readString(timeline, "Id").trim()
        }
        if (snsId.isEmpty()) {
            XLog.w(TAG, "朋友圈菜单没解析到动态：anchor=${describe(anchor)} owner=${describe(owner)} 参数=${describeAll(args)}")
            return
        }
        val target = Target(snsId, info, anchor, menuActivity(anchor, owner, args))
        LAST_TARGET.capture(target)

        val order = 300
        if (like) {
            menuDispatch.bind(MenuSupport.attach(
                    menu, anchor, MENU_LIKE_ID, order, TITLE_LIKE,
                    listOf("icons_filled_like"), null, false
            ), target)
        }
        if (comment) {
            menuDispatch.bind(MenuSupport.attach(
                    menu, anchor, MENU_COMMENT_ID, order + 1, TITLE_COMMENT,
                    listOf("icons_filled_comment"), null, false
            ), target)
        }
        if (forward && !MenuSupport.hasTitle(menu, TITLE_FORWARD)) {
            menuDispatch.bind(MenuSupport.attach(
                    menu, anchor, MENU_FORWARD_ID, order + 2, TITLE_FORWARD,
                    listOf("icons_filled_share"), null, false
            ), target)
        }
        XLog.d(TAG, "朋友圈伪互动菜单已就绪 动态 $snsId，菜单：" + MenuSupport.titles(menu))
    }

    private fun onMenuClicked(action: SnsMenuDispatch.Action, target: Target?) {
        if (target == null) {
            toast("这条动态已失效，请重新长按")
            return
        }
        val activity = target.activity?.takeUnless { it.isFinishing || it.isDestroyed }
                ?: XActivity.current()?.takeUnless { it.isFinishing || it.isDestroyed }
        if (activity == null) {
            toast("当前页面不可用")
            return
        }
        val feature = when (action) {
            SnsMenuDispatch.Action.LIKE -> FEATURE_LIKE
            SnsMenuDispatch.Action.COMMENT -> FEATURE_COMMENT
            SnsMenuDispatch.Action.FORWARD -> FEATURE_FORWARD
        }
        if (!enabled(feature)) return
        if (action == SnsMenuDispatch.Action.FORWARD) {
            SnsForwardRuntime.open(activity, target)
            return
        }
        val featureContext = context ?: return
        val account = com.x.host.SelfAccount.wxid(activity)
        Thread({
            val pool = runCatching { SnsFakeContacts.load(featureContext, account) }.getOrElse {
                XLog.e(TAG, "朋友圈好友读取失败", it)
                emptyArray()
            }
            menuMain.post {
                if (activity.isFinishing || activity.isDestroyed || !enabled(feature) ||
                        com.x.host.SelfAccount.wxid(activity) != account) return@post
                try {
                    if (action == SnsMenuDispatch.Action.LIKE) {
                        val defaultCount = XSettings.snsFakeLikeCount(
                                activity.getSharedPreferences(XSettings.FILE_NAME, Context.MODE_PRIVATE)
                        )
                        SnsFakeDialogs.showLike(activity, target.snsId, defaultCount, pool,
                                { count, selected -> randomLikes(activity, target, pool, count, selected) },
                                { clearLikes(activity, target) })
                    } else {
                        SnsFakeDialogs.showComment(activity, target.snsId, pool) { summary -> apply(target, summary) }
                    }
                    clearMenuFailure()
                } catch (error: Throwable) {
                    menuFailure(error)
                }
            }
        }, "x-fake-sns-pool").start()
    }

    private fun menuFailure(error: Throwable) {
        XLog.e(TAG, "朋友圈菜单操作失败", error)
        for (id in FAKE_FEATURES) {
            FeatureCapability.runtimeFailure(id, "朋友圈菜单操作失败")
        }
        toast("打开朋友圈弹窗失败，请查看日志")
    }

    private fun clearMenuFailure() {
        for (id in FAKE_FEATURES) FeatureCapability.clearRuntime(id, "朋友圈菜单操作失败")
    }

    private fun menuActivity(anchor: View?, owner: Any?, args: List<Any?>): Activity? {
        fun unwrap(context: Context?): Activity? {
            var current = context
            val visited = Collections.newSetFromMap(IdentityHashMap<Context, Boolean>())
            while (current != null && visited.add(current)) {
                if (current is Activity) return current.takeUnless { it.isFinishing || it.isDestroyed }
                current = (current as? ContextWrapper)?.baseContext
            }
            return null
        }
        return unwrap(anchor?.context) ?: unwrap(owner as? Context)
                ?: args.firstNotNullOfOrNull { unwrap(it as? Context) }
                ?: XActivity.current()?.takeUnless { it.isFinishing || it.isDestroyed }
    }

    /** 清空这条动态的全部伪点赞。 */
    private fun clearLikes(activity: Activity, target: Target) {
        val entry = SnsFakeStore.read(activity, target.snsId)
        if (entry.likes.isEmpty()) {
            toast("这条动态没有伪点赞")
            return
        }
        val cleared = entry.likes.size
        Thread({
            val owner = storage
            val snapshot = snapshotMethod
            val ok = owner != null && snapshot != null &&
                    clearOne(activity, owner, snapshot, target.snsId, true, false)
            activity.runOnUiThread {
                if (ok) refresh(target.anchor)
                toast(if (ok) "已清空 $cleared 个伪点赞" else "清理未完成，账本已保留，可重试")
            }
        }, "x-fake-sns-clear").start()
    }

    /** 按弹窗里选的人数凑伪集赞：先挑没点过的真好友，不够的用假人补齐。 */
    private fun randomLikes(
            activity: Activity,
            target: Target,
            pool: Array<Array<String>>,
            want: Int,
            selected: Set<String>
    ) {
        Thread({
            val count = want.coerceIn(0, SnsFakeGeneration.MAX_PER_SUBMIT)
            XSettings.setStringValue(
                    activity.getSharedPreferences(XSettings.FILE_NAME, Context.MODE_PRIVATE),
                    XSettings.KEY_SNS_FAKE_LIKE_COUNT,
                    count.toString()
            )
            val entry = SnsFakeStore.read(activity, target.snsId)
            val existing = entry.likes.mapTo(hashSetOf()) { it.wxId }
            val source = RAW_CACHE[target.snsId] ?: snsObjectBytes(latestInfo(target))
            existing.addAll(SnsFakeCodec.realLikeUsers(loader, source))
            val additions = SnsFakeGeneration.likes(pool, existing, count, selected)
            for (person in additions) entry.likes.add(SnsFakeStore.Like(person.wxId, person.displayName))
            if (additions.isEmpty()) {
                toastOnUi(activity, "所选好友已点赞，没有新增伪点赞")
                return@Thread
            }
            if (!SnsFakeStore.write(activity, target.snsId, entry)) {
                toastOnUi(activity, "保存账本失败，请重试")
                return@Thread
            }
            val real = additions.count { !SnsFakePersonas.isFake(it.wxId) }
            apply(target, "已添加 ${additions.size} 个伪点赞（真好友 $real、假人 ${additions.size - real}）")
        }, "x-fake-like").start()
    }

    /** SnsInfo 每次从库里反序列化都补一次伪节点。 */
    private fun hookRecordLoad(featureContext: FeatureContext) {
        val snsInfo = loadClass(SNS_INFO)
        if (snsInfo == null) {
            XLog.w(TAG, "SnsInfo 未加载，跳过重注入 Hook")
            return
        }
        var hooked = 0
        for (method in snsInfo.declaredMethods) {
            if (Modifier.isStatic(method.modifiers) || method.isSynthetic) continue
            val params = method.parameterTypes
            if (params.size != 1) continue
            if (!Cursor::class.java.isAssignableFrom(params[0]) &&
                    !ContentValues::class.java.isAssignableFrom(params[0])
            ) {
                continue
            }
            val handle = featureContext.hooks.hook(
                    method,
                    XposedInterface.Hooker { chain ->
                        var raw: ByteArray? = null
                        val args = chain.args
                        if (args.size == 1 && args[0] is Cursor) {
                            raw = cursorBlob(args[0] as Cursor, "attrBuf")
                        }
                        val result = chain.proceed()
                        try {
                            val info = chain.thisObject
                            if (raw != null && raw.isNotEmpty()) {
                                rememberBytes(unsigned(readLong(info, "field_snsId")), raw)
                            }
                            mergeIntoTarget(info, raw)
                        } catch (throwable: Throwable) {
                            XLog.w(TAG, "重注入失败：${XLog.errorType(throwable)}")
                        }
                        result
                    },
                    "x.fake_sns.record_load"
            )
            if (handle != null) hooked++
        }
        XLog.d(TAG, "朋友圈伪互动重注入 Hook 安装 $hooked 个")
    }

    private fun rememberBytes(snsId: String, bytes: ByteArray?) {
        if (snsId.isEmpty() || bytes == null || bytes.isEmpty()) return
        if (RAW_CACHE.size > 300) RAW_CACHE.clear()
        RAW_CACHE[snsId] = bytes
    }

    private fun cursorBlob(cursor: Cursor, column: String): ByteArray? {
        return try {
            val index = cursor.getColumnIndex(column)
            if (index < 0) {
                XLog.w(TAG, "游标没有 $column 列：" + cursor.columnNames.contentToString())
                null
            } else {
                cursor.getBlob(index)
            }
        } catch (throwable: Throwable) {
            XLog.w(TAG, "读游标 $column 失败：${XLog.errorType(throwable)}")
            null
        }
    }

    /** SnsInfo 反序列化后立刻把账本里的伪节点合并进去。 */
    private fun mergeIntoTarget(info: Any?, raw: ByteArray?) {
        if (info == null || (likeNodeClass == null && commentNodeClass == null) ||
                PUBLISHING.get() == true
        ) {
            return
        }
        val snsId = unsigned(readLong(info, "field_snsId"))
        if (snsId.isEmpty()) return
        val app = hostContext() ?: return
        if (!SnsFakeStore.has(app, snsId)) return
        val source = if (raw != null && raw.isNotEmpty()) raw else snsObjectBytes(info)
        if (source == null || source.isEmpty()) return
        val merged = SnsFakeCodec.merge(
                loader, likeNodeClass, commentNodeClass, source, SnsFakeStore.read(app, snsId)
        )
        if (merged.changed) {
            writeBytes(info, merged.bytes)
            publish(info)
            XLog.d(TAG, "已重注入伪互动 动态 $snsId")
        }
    }

    /**
     * 把账本里的伪造节点合并进当前动态并刷新时间线。
     *
     * [summary] 是本次操作自己的结果文案：新增和清空说的不是一件事，
     * 不能等刷新完再从账本里反推。
     */
    fun apply(target: Target?, summary: String? = null) {
        if (target == null) return
        val activity = target.activity ?: XActivity.current() ?: return
        val entry = SnsFakeStore.read(activity, target.snsId)
        Thread({
            try {
                val info = latestInfo(target)
                if (info == null) {
                    toastOnUi(activity, "读取这条动态失败")
                    return@Thread
                }
                var source = RAW_CACHE[target.snsId]
                val fromCursor = source != null && source.isNotEmpty()
                if (!fromCursor) {
                    source = snsObjectBytes(info)
                }
                val merged = SnsFakeCodec.merge(
                        loader, likeNodeClass, commentNodeClass, source, entry
                )
                XLog.i(
                        TAG,
                        "伪互动合并：字节=${source?.size ?: 0}" +
                                "，来源=${if (fromCursor) "游标" else "对象"}" +
                                "，有变化=${merged.changed}" +
                                "，账本=赞${entry.likes.size}/评${entry.comments.size}"
                )
                if (source == null || source.isEmpty()) {
                    toastOnUi(activity, "还没读到这条动态的原始数据，先下拉刷新一次朋友圈再试")
                    return@Thread
                }
                if (!merged.changed && !entry.isEmpty()) {
                    toastOnUi(activity, "内容没有变化")
                    return@Thread
                }
                check(merged.success && writeBytes(info, merged.bytes)) { "伪互动数据写入失败" }
                check(persist(info, target.snsId)) { "伪互动存储写入未确认" }
                publish(info)
                activity.runOnUiThread {
                    refresh(target.anchor)
                    toast(summary ?: "伪互动已更新")
                }
            } catch (throwable: Throwable) {
                XLog.e(TAG, "写入朋友圈伪互动失败", throwable)
                toastOnUi(activity, "写入失败，详见日志")
            }
        }, "x-fake-sns").start()
    }

    /** 设置页「清空」：删掉所有动态的伪点赞 / 伪评论，并把已合并进库的伪造节点抹掉。 */
    fun clearAll(app: Context?, clearLikes: Boolean, clearComments: Boolean): Int {
        val storageInstance = storage
        val snapshot = snapshotMethod
        if (app == null || storageInstance == null || snapshot == null || updateMethods.isEmpty()) {
            return -1
        }
        var cleared = 0
        for (snsId in SnsFakeStore.ids(app)) {
            try {
                if (clearOne(app, storageInstance, snapshot, snsId, clearLikes, clearComments)) {
                    cleared++
                }
            } catch (throwable: Throwable) {
                XLog.w(TAG, "清空伪互动失败，动态 $snsId，原因：${XLog.errorType(throwable)}")
            }
        }
        XLog.i(TAG, "设置页清空伪互动：cleared=$cleared likes=$clearLikes comments=$clearComments")
        return cleared
    }

    private fun clearOne(
            app: Context,
            storageInstance: Any,
            snapshot: Method,
            snsId: String,
            clearLikes: Boolean,
            clearComments: Boolean
    ): Boolean {
        val entry = SnsFakeStore.read(app, snsId)
        val touched = (clearLikes && entry.likes.isNotEmpty()) ||
                (clearComments && entry.comments.isNotEmpty())
        if (!touched) return false
        if (clearLikes) entry.likes.clear()
        if (clearComments) entry.comments.clear()
        var info: Any? = null
        try {
            info = snapshot.invoke(storageInstance, java.lang.Long.parseUnsignedLong(snsId))
        } catch (throwable: Throwable) {
            XLog.w(TAG, "清空伪互动取最新 SnsInfo 失败：${XLog.errorType(throwable)}")
        }
        // 摘节点要有真实的 attrBuf：游标抄下来的字节最可靠，其次才是对象上的字段，
        // 两者都取不到时只能退回 getDBInfo 序列化。
        val cached = RAW_CACHE[snsId]
        val fieldBytes = if (info == null) null else readField(info, "field_attrBuf") as? ByteArray
        val source = when {
            cached != null && cached.isNotEmpty() -> cached
            fieldBytes != null && fieldBytes.isNotEmpty() -> fieldBytes
            else -> snsObjectBytes(info)
        }
        if (info == null) return false
        val original = snsObjectBytes(info)
        val cleared = SnsFakeCleanup.clear(source,
                merge = { raw -> SnsFakeCodec.merge(loader, likeNodeClass, commentNodeClass, raw, entry)
                        .takeIf { it.success }?.bytes },
                write = { bytes ->
                    if (!writeBytes(info, bytes)) false
                    else {
                        PUBLISHING.set(true)
                        val persisted = try { persist(info, snsId) } finally { PUBLISHING.set(false) }
                        if (!persisted) writeBytes(info, original)
                        persisted
                    }
                },
                save = { SnsFakeStore.write(app, snsId, entry) })
        if (cleared) { RAW_CACHE.remove(snsId); publish(info) }
        return cleared
    }

    /** 当前动态的伪评论清理。 */
    fun clearComments(activity: Activity, snsId: String) {
        Thread({
            val owner = storage
            val snapshot = snapshotMethod
            val ok = owner != null && snapshot != null && clearOne(activity, owner, snapshot, snsId, false, true)
            activity.runOnUiThread {
                if (ok) refresh(LAST_TARGET.current()?.takeIf { it.snsId == snsId }?.anchor)
                toast(if (ok) "已清空伪评论" else "清理未完成，账本已保留，可重试")
            }
        }, "x-fake-comment-clear").start()
    }

    private fun latestInfo(target: Target): Any? {
        val storageInstance = storage
        val snapshot = snapshotMethod
        if (storageInstance == null || snapshot == null) return target.snsInfo
        return try {
            val info = snapshot.invoke(
                    storageInstance, java.lang.Long.parseUnsignedLong(target.snsId)
            )
            if (info != null) info else target.snsInfo
        } catch (throwable: Throwable) {
            XLog.w(TAG, "读取最新 SnsInfo 失败，退回菜单里的对象：${XLog.errorType(throwable)}")
            target.snsInfo
        }
    }

    /** 把改过 attrBuf 的 SnsInfo 交回微信存储层。 */
    private fun publish(info: Any?) {
        if (info == null || replaceMethods.isEmpty() || PUBLISHING.get() == true) return
        val storageInstance = storage
        if (storageInstance == null) {
            XLog.w(TAG, "存储层实例未就绪，伪互动只改对象")
            return
        }
        PUBLISHING.set(true)
        try {
            for (method in replaceMethods) {
                try {
                    method.isAccessible = true
                    val result = method.invoke(storageInstance, info)
                    XLog.d(TAG, "伪互动回写缓存：${method.name} 返回 $result")
                    if (result == true) return
                } catch (throwable: Throwable) {
                    XLog.w(TAG, "回写缓存失败 ${method.name}: ${XLog.errorType(throwable)}")
                }
            }
        } finally {
            PUBLISHING.set(false)
        }
    }

    private fun persist(info: Any?, snsId: String): Boolean {
        val storageInstance = storage
        if (storageInstance == null || updateMethods.isEmpty()) {
            XLog.w(TAG, "存储层未就绪，伪互动只改内存")
            return false
        }
        val id = try {
            java.lang.Long.parseUnsignedLong(snsId)
        } catch (_: Throwable) {
            return false
        }
        for (method in updateMethods) {
            try {
                method.isAccessible = true
                val result = method.invoke(storageInstance, id, info)
                XLog.d(TAG, "伪互动写库：${method.name} 返回 $result")
                if (result == true) return true
            } catch (throwable: Throwable) {
                XLog.w(TAG, "写库失败 ${method.name}: ${XLog.errorType(throwable)}")
            }
        }
        return false
    }

    /** 写库只改了磁盘，界面还拿着内存里的旧 SnsInfo，必须让列表重新查一次。 */
    private fun refresh(anchor: View?) {
        val root = anchor?.rootView ?: return
        val recycler = findRecycler(anchor)
        val refreshed = recycler != null && refreshImproveList(recycler)
        XLog.i(
                TAG,
                "朋友圈刷新：列表=${recycler?.javaClass?.name ?: "未找到"}" +
                        "，重载=$refreshed，刷新方法=${mvvmRefreshMethods.size}"
        )
        if (!refreshed) {
            val list = findList(root)
            if (list != null) {
                val adapter = list.adapter
                if (adapter != null) invokeNoArg(adapter, "notifyDataSetChanged")
                try {
                    list.invalidateViews()
                } catch (_: Throwable) {
                    // 列表已销毁就只留下面的整树重绘
                }
            }
        }
        root.requestLayout()
        root.invalidate()
    }

    private fun refreshImproveList(recycler: View): Boolean {
        val adapter = invokeNoArg(recycler, "getAdapter") ?: return false
        val wanted = mvvmClass
        val list = if (wanted == null) null else findNested(adapter, wanted)
        if (list != null) {
            for (method in mvvmRefreshMethods) {
                // 刷新方法可能声明在子类上（如 ConcurrentMvvmList），实例类型不匹配的直接跳过，
                // 不必每次都撞出一次异常再记一条失败日志。
                if (!accepts(method, list)) continue
                try {
                    method.isAccessible = true
                    val result = if (Modifier.isStatic(method.modifiers)) {
                        method.invoke(null, list, null, 1, null)
                    } else {
                        method.invoke(list)
                    }
                    XLog.d(TAG, "朋友圈列表重载：${method.name} 返回 $result")
                    invokeNoArg(adapter, "notifyDataSetChanged")
                    return true
                } catch (throwable: Throwable) {
                    XLog.w(TAG, "朋友圈列表重载失败：${method.name}（${throwable.javaClass.simpleName}）")
                }
            }
        }
        invokeNoArg(adapter, "notifyDataSetChanged")
        return false
    }

    /** 刷新方法的第一个参数（静态）或所属类（实例）必须能接住当前的 MvvmList。 */
    private fun accepts(method: Method, target: Any): Boolean {
        if (Modifier.isStatic(method.modifiers)) {
            val types = method.parameterTypes
            return types.isNotEmpty() && types[0].isInstance(target)
        }
        return method.parameterCount == 0 && method.declaringClass.isInstance(target)
    }

    /** 从长按的锚点往上找 RecyclerView。 */
    private fun findRecycler(anchor: View?): View? {
        var current = anchor
        for (index in 0 until 12) {
            if (current == null) return null
            if (current.javaClass.name.contains("RecyclerView")) return current
            val parent: ViewParent? = current.parent
            current = if (parent is View) parent else null
        }
        return null
    }

    /** 在 adapter 的对象图里找 MvvmList。 */
    private fun findNested(root: Any?, wanted: Class<*>): Any? {
        val visited: MutableSet<Any> =
                Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        // 刷新跑在主线程，adapter 对象图意外变大时按节点数封顶，别把界面卡住。
        return search(root, wanted, visited, 0, intArrayOf(0))
    }

    private fun search(
            value: Any?,
            wanted: Class<*>,
            visited: MutableSet<Any>,
            depth: Int,
            budget: IntArray
    ): Any? {
        if (value == null || depth > 6 || ++budget[0] > SEARCH_LIMIT) return null
        if (wanted.isInstance(value)) return value
        val type = value.javaClass
        if (type.isPrimitive || value is CharSequence || value is Number ||
                value is Boolean || type.isEnum || !visited.add(value)
        ) {
            return null
        }
        val name = type.name
        if (!name.startsWith("com.tencent.mm.") && !name.startsWith("androidx.") &&
                !name.startsWith("android.widget.") && !name.startsWith("java.util.")
        ) {
            return null
        }
        var current: Class<*>? = type
        while (current != null && current != Any::class.java) {
            val fields = try {
                current.declaredFields
            } catch (_: Throwable) {
                current = current.superclass
                continue
            }
            for (field in fields) {
                if (field.type.isPrimitive || Modifier.isStatic(field.modifiers)) continue
                try {
                    field.isAccessible = true
                    val found = search(field.get(value), wanted, visited, depth + 1, budget)
                    if (found != null) return found
                } catch (_: Throwable) {
                    // 单个字段读不到不影响其它分支
                }
            }
            current = current.superclass
        }
        return null
    }

    /** SnsInfo 反序列化跑在 DB 线程，取宿主 Application，缺失时退回前台 Activity。 */
    fun hostContext(): Context? {
        context?.appContext?.let { return it }
        return XActivity.current()?.applicationContext
    }

    private fun loadClass(name: String): Class<*>? {
        val classLoader = loader ?: return null
        return try {
            Class.forName(name, false, classLoader)
        } catch (_: Throwable) {
            null
        }
    }

    private fun invokeNoArg(target: Any?, name: String): Any? {
        if (target == null) return null
        return try {
            val method = target.javaClass.getMethod(name)
            method.isAccessible = true
            method.invoke(target)
        } catch (_: Throwable) {
            null
        }
    }

    private fun findList(view: View?): AbsListView? {
        if (view == null) return null
        if (view is AbsListView) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                val found = findList(view.getChildAt(index))
                if (found != null) return found
            }
        }
        return null
    }

    /** 从菜单回调的对象图里按类名找目标：先看 view/tag，再看父链，最后看 owner 和参数。 */
    private fun findByClass(
            anchor: View?,
            owner: Any?,
            args: List<Any?>,
            className: String
    ): Any? {
        val visited: MutableSet<Any> =
                Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        var found = walk(anchor, visited, 0, className)
        if (found != null) return found
        var parent = anchor
        for (index in 0 until 8) {
            if (parent == null) break
            found = walk(parent.tag, visited, 0, className)
            if (found != null) return found
            val next: ViewParent? = parent.parent
            parent = if (next is View) next else null
        }
        found = walk(owner, visited, 0, className)
        if (found != null) return found
        for (arg in args) {
            found = walk(arg, visited, 0, className)
            if (found != null) return found
        }
        return null
    }

    private fun walk(value: Any?, visited: MutableSet<Any>, depth: Int, wanted: String): Any? {
        if (value == null || depth > 5) return null
        val type = value.javaClass
        if (wanted == type.name) return value
        if (type.isPrimitive || value is CharSequence || value is Number ||
                value is Boolean || type.isEnum
        ) {
            return null
        }
        if (!visited.add(value)) return null
        if (value is Array<*>) {
            for (item in value) {
                val found = walk(item, visited, depth + 1, wanted)
                if (found != null) return found
            }
            return null
        }
        if (value is Iterable<*>) {
            var guard = 0
            for (item in value) {
                guard++
                if (guard > 200) break
                val found = walk(item, visited, depth + 1, wanted)
                if (found != null) return found
            }
            return null
        }
        if (value is View) {
            val tag = walk(value.tag, visited, depth + 1, wanted)
            if (tag != null) return tag
            var current: View = value
            for (index in 0 until 6) {
                val parent: ViewParent? = current.parent
                if (parent !is View) return null
                if (!visited.add(parent)) return null
                val found = walkFields(parent, visited, depth + 1, wanted)
                if (found != null) return found
                if (parent is AbsListView ||
                        parent.javaClass.name.contains("RecyclerView")
                ) {
                    return null
                }
                current = parent
            }
            return null
        }
        return walkFields(value, visited, depth, wanted)
    }

    /** 逐字段下钻；调用方保证 value 已经登记到 visited。 */
    private fun walkFields(
            value: Any,
            visited: MutableSet<Any>,
            depth: Int,
            wanted: String
    ): Any? {
        var current: Class<*>? = value.javaClass
        while (current != null && current != Any::class.java) {
            val fields = try {
                current.declaredFields
            } catch (_: Throwable) {
                current = current.superclass
                continue
            }
            var guard = 0
            for (field in fields) {
                guard++
                if (guard > 150) break
                if (field.type.isPrimitive || Modifier.isStatic(field.modifiers)) continue
                try {
                    field.isAccessible = true
                    val found = walk(field.get(value), visited, depth + 1, wanted)
                    if (found != null) return found
                } catch (_: Throwable) {
                    // 单个字段读不到不影响其它分支
                }
            }
            current = current.superclass
        }
        return null
    }

    fun enabled(featureId: String): Boolean {
        val current = context ?: return false
        return try {
            when (featureId) {
                FEATURE_LIKE -> FeatureSwitch.on(
                        current.config, XConfig.KEY_FAKE_SNS_LIKE, XConfig.DEFAULT_FAKE_SNS_LIKE
                )
                FEATURE_COMMENT -> FeatureSwitch.on(
                        current.config,
                        XConfig.KEY_FAKE_SNS_COMMENT,
                        XConfig.DEFAULT_FAKE_SNS_COMMENT
                )
                FEATURE_FORWARD -> FeatureSwitch.on(
                        current.config,
                        XConfig.KEY_FAKE_SNS_FORWARD,
                        XConfig.DEFAULT_FAKE_SNS_FORWARD
                )
                else -> false
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun accessible(method: Method?): Method? {
        if (method != null) {
            try {
                method.isAccessible = true
            } catch (_: Throwable) {
                // 打不开就按原样用
            }
        }
        return method
    }

    private fun readField(target: Any?, name: String): Any? = SnsSupport.field(target, name)

    private fun readLong(target: Any?, name: String): Long {
        val value = readField(target, name)
        return if (value is Number) value.toLong() else 0L
    }

    private fun readString(target: Any?, name: String): String {
        return SnsSupport.readString(target, name)
    }

    private fun unsigned(value: Long): String =
            if (value == 0L) "" else java.lang.Long.toUnsignedString(value)

    private fun describe(value: Any?): String = value?.javaClass?.name ?: "null"

    private fun describeAll(args: List<Any?>): String {
        val builder = StringBuilder("[")
        for (index in args.indices) {
            if (index > 0) builder.append(", ")
            val arg = args[index]
            builder.append(describe(arg))
            if (arg is View) {
                builder.append("(tag=").append(describe(arg.tag)).append(')')
            }
        }
        return builder.append(']').toString()
    }

    /** 取 SnsInfo 里 SnsObject 的序列化字节。 */
    private fun snsObjectBytes(info: Any?): ByteArray? {
        if (info == null) return null
        return try {
            val getter = declared(info.javaClass, "getDBInfo")
            if (getter == null) {
                XLog.w(TAG, "SnsInfo 上没有 getDBInfo")
                return null
            }
            getter.isAccessible = true
            val snsObject = getter.invoke(info) ?: return null
            val toBytes = declared(snsObject.javaClass, "toByteArray") ?: return null
            toBytes.isAccessible = true
            val value = toBytes.invoke(snsObject)
            if (value is ByteArray) value else null
        } catch (throwable: Throwable) {
            XLog.w(TAG, "取 SnsObject 字节失败：${XLog.errorType(throwable)}")
            null
        }
    }

    private fun declared(type: Class<*>, name: String): Method? {
        var current: Class<*>? = type
        while (current != null && current != Any::class.java) {
            try {
                return current.getDeclaredMethod(name)
            } catch (_: Throwable) {
                current = current.superclass
            }
        }
        return null
    }

    private fun writeBytes(target: Any?, bytes: ByteArray?): Boolean {
        if (target == null || bytes == null) return false
        var current: Class<*>? = target.javaClass
        while (current != null) {
            try {
                val field: Field = current.getDeclaredField("field_attrBuf")
                field.isAccessible = true
                field.set(target, bytes)
                return true
            } catch (_: Throwable) {
                current = current.superclass
            }
        }
        try {
            val setter = target.javaClass.getMethod("setAttrBuf", ByteArray::class.java)
            setter.isAccessible = true
            setter.invoke(target, bytes)
            return true
        } catch (throwable: Throwable) {
            XLog.w(TAG, "attrBuf 写回失败：${XLog.errorType(throwable)}")
        }
        return false
    }

    private fun toast(text: String) {
        toastOnUi(XActivity.current(), text)
    }

    private fun toastOnUi(activity: Activity?, text: String) {
        if (activity == null) {
            XLog.i(TAG, text)
            return
        }
        activity.runOnUiThread {
            try {
                com.x.core.XToast.show(activity, text)
            } catch (_: Throwable) {
                // Activity 已销毁就不弹了
            }
        }
    }
}
