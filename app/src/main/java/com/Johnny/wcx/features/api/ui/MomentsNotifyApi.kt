package com.Johnny.wcx.features.api.ui

import android.view.View
import android.view.ViewGroup
import com.Johnny.wcx.features.api.core.WeApi
import com.Johnny.wcx.features.core.ApiFeature
import com.Johnny.wcx.features.core.Feature
import com.Johnny.wcx.preferences.WePrefs
import com.Johnny.wcx.utils.WeLogger
import dev.ujhhgtg.reflekt.utils.toClass
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 朋友圈删除通知契约（v2.1，纯反射直连）。
 *
 * **不实现 IResolveDex、不注册任何 dexMethod 委托**：v2.0 把这里做成 DexKit 条目后，
 * 首次启动必然无缓存 → 进入 DexKit 全量扫描 + 弹不可关闭的适配对话框，
 * 表现为微信启动卡死/黑屏/模块像没加载（同一机制也解释了 v1.12 的启动卡顿）。
 * 这里改按 8.0.80/3220 契约（RT host JSON 解密所得）硬反射定位，
 * 零扫描、零缓存依赖、装完即用；解析失败只记日志并让本功能不生效，绝不阻塞启动。
 *
 * 拦截原理：hook oplog 删除通知处理 f3.L（评论 h==9）/ f3.R（动态 h==11），命中即吞通知。
 */
@Feature(
    name = "朋友圈删除通知契约",
    categories = ["API"],
    description = "按 8.0.80/3220 契约反射定位删除通知入口与渲染挂点（不参与 DEX 扫描）"
)
object MomentsNotifyApi : ApiFeature() {

    private const val TAG = "MomentsNotifyApi"

    const val NOTIFY_TYPE_COMMENT_DELETE = 9
    const val NOTIFY_TYPE_MOMENT_DELETE = 11

    // ── 8.0.80（国内 vc3220）契约名，来自 RT 自带 host 契约解密，只收录改名条目 ──
    private const val CLS_F3 = "com.tencent.mm.plugin.sns.model.f3"
    private const val CLS_P4 = "com.tencent.mm.plugin.sns.model.p4"
    private const val CLS_W1 = "com.tencent.mm.plugin.sns.storage.w1"
    private const val CLS_SNS_OBJECT = "com.tencent.mm.protocal.protobuf.SnsObject"
    private const val CLS_IMPROVE_UIC = "com.tencent.mm.plugin.sns.ui.improve.component.data.ImproveDataUIC"
    private const val CLS_ADAPTER = "com.tencent.mm.plugin.sns.ui.rq"
    private const val CLS_BASE_ITEM = "com.tencent.mm.plugin.sns.ui.item.BaseTimeLineItem"
    private const val CLS_IMPROVE_LAYOUT = "com.tencent.mm.plugin.sns.ui.improve.view.ImproveInteractionLayout"
    private const val CLS_CL4P = "com.tencent.mm.plugin.sns.ui.cl4.p"
    private const val CLS_TAG_WRAPPER = "com.tencent.mm.plugin.sns.ui.xj4.v"

    private fun cls(name: String): Class<*>? = runCatching { name.toClass() }.getOrNull()

    // ── 删除通知入口：f3 中所有 (6 参, boolean 返回) 的方法（名字 L/R） ──────────
    // L=评论删除、R=动态删除；按运行时 pi6.h 分流，不依赖名字区分。
    val deleteNotifyMethods: List<Method> by lazy {
        val c = cls(CLS_F3) ?: return@lazy emptyList()
        c.declaredMethods.filter {
            it.name in setOf("L", "R") &&
                it.parameterCount == 6 &&
                it.returnType == java.lang.Boolean.TYPE
        }.sortedBy { it.name }
    }

    // ── 评论删除确认：p4.hk() → w1；w1.K1(long,long,int) ─────────────────────
    private val commentStorageGetter: Method? by lazy {
        val c = cls(CLS_P4) ?: return@lazy null
        c.declaredMethods.firstOrNull {
            it.name == "hk" && it.parameterCount == 0 && Modifier.isStatic(it.modifiers) &&
                it.returnType.name == CLS_W1
        } ?: c.declaredMethods.firstOrNull {
            it.parameterCount == 0 && Modifier.isStatic(it.modifiers) && it.returnType.name == CLS_W1
        }
    }

    private val commentDeleteConfirm: Method? by lazy {
        val c = cls(CLS_W1) ?: return@lazy null
        runCatching {
            c.getDeclaredMethod("K1", java.lang.Long.TYPE, java.lang.Long.TYPE, java.lang.Integer.TYPE)
        }.getOrNull()
    }

    // ── 渲染挂点 ──────────────────────────────────────────────────────────────
    /** rq.getView(int, View, ViewGroup) → View：时间线 item 绑定（角标挂载点）。 */
    val adapterGetView: Method? by lazy {
        val c = cls(CLS_ADAPTER) ?: return@lazy null
        runCatching { c.getMethod("getView", Integer.TYPE, View::class.java, ViewGroup::class.java) }.getOrNull()
    }

    /** BaseTimeLineItem.E(View, CharSequence, CharSequence, int, int, jj6, lu)：旧流评论渲染。 */
    val baseItemCommentRender: Method? by lazy {
        val c = cls(CLS_BASE_ITEM) ?: return@lazy null
        c.declaredMethods.firstOrNull {
            it.name == "E" && it.parameterCount == 7 &&
                it.parameterTypes[0].name == "android.view.View" &&
                it.parameterTypes[1].name == "java.lang.CharSequence" &&
                it.parameterTypes[2].name == "java.lang.CharSequence" &&
                it.parameterTypes[3].name == "int" && it.parameterTypes[4].name == "int"
        }
    }

    /** ImproveInteractionLayout.j(cl4.p, boolean, int) → CharSequence：新流评论渲染。 */
    val improveCommentRenderJ: Method? by lazy {
        val c = cls(CLS_IMPROVE_LAYOUT) ?: return@lazy null
        c.declaredMethods.firstOrNull {
            it.name == "j" && it.parameterCount == 3 &&
                it.returnType.name == "java.lang.CharSequence" &&
                it.parameterTypes[0].name == CLS_CL4P
        }
    }

    // ── 通知对象（gd5.sf6）字段读取 ───────────────────────────────────────────
    fun notifyType(pi6: Any?): Int = readIntField(pi6, "h") ?: -1
    fun notifyCommentId(pi6: Any?): Int = readIntField(pi6, "p") ?: 0
    fun notifyInitiator(pi6: Any?): String? = readField(pi6, "d") as? String

    // ── SnsInfo 读取与有效性 ──────────────────────────────────────────────────
    fun snsId(info: Any?): Long = readLongField(info, "field_snsId") ?: 0L
    fun snsOwner(info: Any?): String? = readField(info, "field_userName") as? String
    fun snsSourceType(info: Any?): Int = readIntField(info, "field_sourceType") ?: 0
    fun snsAttrBuf(info: Any?): ByteArray? = readField(info, "field_attrBuf") as? ByteArray

    /** RT 同构有效性检查：snsId≠0、createTime>0、userName 非空、非广告/死项/待发、content 与 attrBuf 非空。 */
    fun snsValid(info: Any?): Boolean {
        if (info == null) return false
        return runCatching {
            if (snsId(info) == 0L) return false
            val createTime = info.javaClass.getMethod("getCreateTime").invoke(info) as? Int ?: return false
            if (createTime <= 0) return false
            val owner = snsOwner(info)
            if (owner.isNullOrEmpty()) return false
            if (info.javaClass.getMethod("isAd").invoke(info) == true) return false
            if (info.javaClass.getMethod("isDieItem").invoke(info) == true) return false
            if (info.javaClass.getMethod("isWaitPost").invoke(info) == true) return false
            val content = readField(info, "field_content") as? ByteArray
            if (content == null || content.isEmpty()) return false
            val attr = snsAttrBuf(info)
            if (attr == null || attr.isEmpty()) return false
            true
        }.getOrElse { false }
    }

    // ── 评论对象与 SnsObject ─────────────────────────────────────────────────
    /** 从 SnsInfo.attrBuf 解析 SnsObject，返回 CommentUserList（LinkedList<jj6>）。 */
    fun commentList(info: Any?): List<Any> {
        val attr = snsAttrBuf(info) ?: return emptyList()
        return runCatching {
            val c = cls(CLS_SNS_OBJECT) ?: return emptyList()
            val obj = c.getMethod("parseFrom", ByteArray::class.java).invoke(null, attr) ?: return emptyList()
            val list = c.getField("CommentUserList").get(obj) as? List<*> ?: return emptyList()
            list.filterNotNull()
        }.getOrElse { emptyList() }
    }

    fun commentSvrId(comment: Any?): Int = readIntField(comment, "m") ?: 0
    fun commentAuthor(comment: Any?): String? = readField(comment, "d") as? String

    /** RT 同构评论可保留检查：作者非空、i>0、m≠0、r≠0、s==0。 */
    fun commentRetainable(comment: Any?): Boolean {
        if (comment == null) return false
        return runCatching {
            val author = commentAuthor(comment)
            if (author.isNullOrEmpty()) return false
            if ((readIntField(comment, "i") ?: 0) <= 0) return false
            if (commentSvrId(comment) == 0) return false
            if ((readLongField(comment, "r") ?: 0L) == 0L) return false
            (readIntField(comment, "s") ?: -1) == 0
        }.getOrElse { false }
    }

    /** 删除通知确认：p4.hk().K1(snsId, commentId, 9) 非 null。解析失败视为不确认。 */
    fun confirmCommentDelete(snsId: Long, commentId: Int): Boolean {
        val getter = commentStorageGetter
        val confirm = commentDeleteConfirm
        if (getter == null || confirm == null) {
            WeLogger.w(TAG, "评论删除确认方法未解析，跳过拦截")
            return false
        }
        return runCatching {
            val storage = getter.invoke(null) ?: return false
            confirm.invoke(storage, snsId, commentId.toLong(), NOTIFY_TYPE_COMMENT_DELETE) != null
        }.getOrElse {
            WeLogger.w(TAG, "评论删除确认调用失败", it)
            false
        }
    }

    // ── UI 本地删除队列（ImproveDataUIC.u 静态 List<Long>） ───────────────────
    private val uicQueueField: Field? by lazy {
        runCatching {
            cls(CLS_IMPROVE_UIC)?.getDeclaredField("u")?.apply { isAccessible = true }
        }.getOrNull()
    }

    fun uiDeleteQueueContains(snsId: Long): Boolean {
        val f = uicQueueField ?: return false
        return runCatching {
            val list = f.get(null) as? List<*> ?: return false
            list.contains(snsId)
        }.getOrElse { false }
    }

    // ── view.tag → localId → SnsInfo（严格按 8.0.80 包装类 xj4.v 判定）───────────
    private val tagWrapperClass: Class<*>? by lazy { cls(CLS_TAG_WRAPPER) }
    private val tagWrapperField: Field? by lazy {
        tagWrapperClass?.declaredFields
            ?.firstOrNull { it.name == "b" && it.type == java.lang.Integer.TYPE }
            ?.apply { isAccessible = true }
    }

    private val localIdCache = object : LinkedHashMap<Int, Any?>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Any?>?): Boolean = size > 200
    }

    /**
     * 时间线 item 的 view.tag 是 xj4.v 包装对象，int 字段 b = 本地 rowid。
     * 严格类型判定再查库（v2.0 的「任何带 int 字段 b 的对象都试」会在滚动时狂查库）。
     */
    fun snsInfoFromTag(tag: Any?): Any? {
        if (tag == null) return null
        val wrapper = tagWrapperClass ?: return null
        if (!wrapper.isInstance(tag)) return null
        val field = tagWrapperField ?: return null
        val localId = runCatching { field.getInt(tag) }.getOrNull() ?: return null
        if (localId <= 0) return null
        synchronized(localIdCache) {
            if (localIdCache.containsKey(localId)) return localIdCache[localId]
        }
        val info = WeMomentsApi.getSnsInfoByLocalId(localId)
        synchronized(localIdCache) { localIdCache[localId] = info }
        return info
    }

    /** 旧流评论渲染 E 的 args[6]（lu 包装）字段 a = SnsInfo。 */
    fun snsInfoFromCommentWrapper(wrapper: Any?): Any? = readField(wrapper, "a")

    /** 新流评论渲染的 args[0]（cl4.p）：Y0() → SnsInfo。 */
    fun improveSnsInfo(provider: Any?): Any? = runCatching {
        provider?.javaClass?.getMethod("Y0")?.invoke(provider)
    }.getOrNull()

    fun improveCommentList(provider: Any?): List<Any> = runCatching {
        val list = provider?.javaClass?.getMethod("getCommentList")?.invoke(provider) as? List<*>
        list?.filterNotNull() ?: emptyList()
    }.getOrElse { emptyList() }

    // ── 保留标记持久化（按账号，SharedPreferences StringSet） ─────────────────
    private const val CAP = 5000
    private val retainedMoments = LinkedHashSet<Long>()
    private val retainedComments = LinkedHashSet<String>()
    private var loadedFor: String? = null

    private fun momentsKey(wxid: String) = "moments_retained_$wxid"
    private fun commentsKey(wxid: String) = "moments_comments_retained_$wxid"

    @Synchronized
    fun ensureLoaded() {
        val self = WeApi.selfWxId
        if (self.isEmpty() || loadedFor == self) return
        loadedFor = self
        retainedMoments.clear()
        retainedComments.clear()
        WePrefs.getStringSetOrDef(momentsKey(self), emptySet())
            .mapNotNull { it.toLongOrNull() }.forEach { retainedMoments.add(it) }
        WePrefs.getStringSetOrDef(commentsKey(self), emptySet()).forEach { retainedComments.add(it) }
        WeLogger.i(TAG, "保留标记加载: wxid=$self 动态=${retainedMoments.size} 评论=${retainedComments.size}")
    }

    @Synchronized
    fun retainMoment(snsId: Long) {
        if (snsId == 0L || snsId == Long.MAX_VALUE) return
        ensureLoaded()
        if (!retainedMoments.add(snsId)) return
        while (retainedMoments.size > CAP) retainedMoments.remove(retainedMoments.first())
        val self = WeApi.selfWxId
        if (self.isNotEmpty()) WePrefs.putStringSet(momentsKey(self), retainedMoments.map { it.toString() }.toSet())
    }

    @Synchronized
    fun retainComment(snsId: Long, commentId: Int) {
        if (snsId == 0L || commentId == 0) return
        ensureLoaded()
        val key = "$snsId:$commentId"
        if (!retainedComments.add(key)) return
        while (retainedComments.size > CAP) retainedComments.remove(retainedComments.first())
        val self = WeApi.selfWxId
        if (self.isNotEmpty()) WePrefs.putStringSet(commentsKey(self), retainedComments.toSet())
    }

    @Synchronized
    fun isMomentRetained(snsId: Long): Boolean {
        ensureLoaded()
        return snsId in retainedMoments
    }

    @Synchronized
    fun isCommentRetained(snsId: Long, commentId: Int): Boolean {
        ensureLoaded()
        return "$snsId:$commentId" in retainedComments
    }

    // ── 反射小工具 ────────────────────────────────────────────────────────────
    private fun readField(obj: Any?, name: String): Any? {
        if (obj == null) return null
        return runCatching {
            var c: Class<*>? = obj.javaClass
            while (c != null && c != Any::class.java) {
                try {
                    val f = c.getDeclaredField(name)
                    f.isAccessible = true
                    return f.get(obj)
                } catch (_: NoSuchFieldException) {
                    c = c.superclass
                }
            }
            null
        }.getOrNull()
    }

    private fun readIntField(obj: Any?, name: String): Int? = readField(obj, name) as? Int
    private fun readLongField(obj: Any?, name: String): Long? = (readField(obj, name) as? Number)?.toLong()

    override fun onEnable() {
        WeLogger.i(
            TAG,
            "反射契约: f3(L/R)=${deleteNotifyMethods.map { it.name }} " +
                "getView=${adapterGetView != null} E=${baseItemCommentRender != null} " +
                "improveJ=${improveCommentRenderJ != null} confirm=${commentDeleteConfirm != null} " +
                "tagWrapper=${tagWrapperClass != null}/${tagWrapperField != null}"
        )
    }
}