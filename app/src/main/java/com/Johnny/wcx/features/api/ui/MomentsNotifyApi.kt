package com.Johnny.wcx.features.api.ui

import com.Johnny.wcx.dexkit.abc.IResolveDex
import com.Johnny.wcx.dexkit.dsl.dexMethod
import com.Johnny.wcx.features.api.core.WeApi
import com.Johnny.wcx.features.core.ApiFeature
import com.Johnny.wcx.features.core.Feature
import com.Johnny.wcx.preferences.WePrefs
import com.Johnny.wcx.utils.WeLogger
import dev.ujhhgtg.reflekt.utils.toClass
import java.lang.reflect.Field
import java.lang.reflect.Modifier

/**
 * 朋友圈删除通知层契约（v2.0，RT 同构路线）。
 *
 * 目标版本：微信 8.0.80 国内版（versionCode 3220）。混淆名来自 RT WeChat 0.9.15
 * 自带的宿主契约 assets/host/8.0.80.json（AES-GCM 解密后提取），并经结构 matcher 双重校验。
 * 稳定类（SnsInfo / SnsObject / f2 / f3 / p4 / w1 / BaseTimeLineItem / ImproveInteractionLayout）
 * 在 8.0.79→8.0.80 契约中均无重映射；漂移的方法名（V1/K1/hk/rq 等）按 3220 契约硬配，
 * 解析失败时 allowFailure 委托置 placeholder，功能侧记日志并跳过，不崩溃。
 *
 * 拦截原理：hook 微信 oplog 删除通知处理方法 f3.L（评论，type=9）/ f3.R（动态，type=11），
 * 命中即 result=true 吞掉通知 —— 本地删库、UPDATE 隐藏、UI 移除全部不会发生。
 */
@Feature(
    name = "朋友圈删除通知契约",
    categories = ["API"],
    description = "定位朋友圈删除通知处理入口与渲染标记挂点（8.0.80/3220）"
)
object MomentsNotifyApi : ApiFeature(), IResolveDex {

    private const val TAG = "MomentsNotifyApi"

    const val NOTIFY_TYPE_COMMENT_DELETE = 9
    const val NOTIFY_TYPE_MOMENT_DELETE = 11

    private const val CLS_F3 = "com.tencent.mm.plugin.sns.model.f3"
    private const val CLS_P4 = "com.tencent.mm.plugin.sns.model.p4"
    private const val CLS_W1 = "com.tencent.mm.plugin.sns.storage.w1"
    private const val CLS_SNS_INFO = "com.tencent.mm.plugin.sns.storage.SnsInfo"
    private const val CLS_SNS_OBJECT = "com.tencent.mm.protocal.protobuf.SnsObject"
    private const val CLS_IMPROVE_UIC = "com.tencent.mm.plugin.sns.ui.improve.component.data.ImproveDataUIC"
    private const val CLS_ADAPTER = "com.tencent.mm.plugin.sns.ui.rq"
    private const val CLS_BASE_ITEM = "com.tencent.mm.plugin.sns.ui.item.BaseTimeLineItem"
    private const val CLS_IMPROVE_LAYOUT = "com.tencent.mm.plugin.sns.ui.improve.view.ImproveInteractionLayout"

    // ── 通知层 hook 目标 ──────────────────────────────────────────────────────

    /** f3.L(qi6, pi6, long snsId, long, String, n3) → boolean：评论删除通知处理。 */
    val methodCommentDeleteNotify by dexMethod(allowFailure = true) {
        matcher {
            declaredClass(CLS_F3)
            name = "L"
            paramCount = 6
            returnType = "boolean"
        }
    }

    /** f3.R(同上) → boolean：朋友圈删除通知处理。 */
    val methodMomentDeleteNotify by dexMethod(allowFailure = true) {
        matcher {
            declaredClass(CLS_F3)
            name = "R"
            paramCount = 6
            returnType = "boolean"
        }
    }

    /** p4.hk() → w1（SnsCommentStorage），静态。8.0.79 名 bk。 */
    private val methodCommentStorageGetter by dexMethod(allowFailure = true) {
        matcher {
            declaredClass(CLS_P4)
            modifiers = Modifier.STATIC
            paramCount = 0
            returnType(CLS_W1)
        }
    }

    /** w1.K1(long snsId, long commentId, int type)：删除通知确认。8.0.79 名 U1。 */
    private val methodCommentDeleteConfirm by dexMethod(allowFailure = true) {
        matcher {
            declaredClass(CLS_W1)
            name = "K1"
            paramTypes("long", "long", "int")
        }
    }

    // ── 渲染层挂点 ────────────────────────────────────────────────────────────

    /** rq.getView(int, View, ViewGroup) → View：时间线适配器绑定（8.0.79 类名 pq）。 */
    val methodAdapterGetView by dexMethod(allowFailure = true) {
        matcher {
            declaredClass(CLS_ADAPTER)
            name = "getView"
            paramTypes("int", "android.view.View", "android.view.ViewGroup")
            returnType("android.view.View")
        }
    }

    /** BaseTimeLineItem.E(View, CharSequence, CharSequence, int, int, jj6, lu)：旧流评论渲染。 */
    val methodBaseItemCommentRender by dexMethod(allowFailure = true) {
        matcher {
            declaredClass(CLS_BASE_ITEM)
            name = "E"
            paramCount = 7
        }
    }

    /** ImproveInteractionLayout.j(p, boolean, int)：新流评论渲染入口之一。 */
    val methodImproveCommentRenderJ by dexMethod(allowFailure = true) {
        matcher {
            declaredClass(CLS_IMPROVE_LAYOUT)
            name = "j"
            paramCount = 3
        }
    }

    /** ImproveInteractionLayout.k(p, ImproveCommentView, int)：新流评论渲染入口之二。 */
    val methodImproveCommentRenderK by dexMethod(allowFailure = true) {
        matcher {
            declaredClass(CLS_IMPROVE_LAYOUT)
            name = "k"
            paramCount = 3
        }
    }

    // ── 通知对象（pi6 = gd5.sf6）字段读取 ─────────────────────────────────────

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

    // ── 评论对象（jj6 = gd5.mg6）与 SnsObject ─────────────────────────────────

    /** 从 SnsInfo.attrBuf 解析 SnsObject，返回 CommentUserList（LinkedList<jj6>）。 */
    fun commentList(info: Any?): List<Any> {
        val attr = snsAttrBuf(info) ?: return emptyList()
        return runCatching {
            val cls = CLS_SNS_OBJECT.toClass()
            val obj = cls.getMethod("parseFrom", ByteArray::class.java).invoke(null, attr) ?: return emptyList()
            val list = cls.getField("CommentUserList").get(obj) as? List<*> ?: return emptyList()
            list.filterNotNull()
        }.getOrElse { emptyList() }
    }

    fun commentSvrId(comment: Any?): Int = readIntField(comment, "m") ?: 0
    fun commentAuthor(comment: Any?): String? = readField(comment, "d") as? String

    /** 诊断用：通知对象的 int 字段摘要（判断 `p` 是否真是评论 id）。 */
    fun describeNotify(pi6: Any?): String = runCatching {
        val fields = pi6?.javaClass?.declaredFields
            ?.filter { it.type == Int::class.javaPrimitiveType && !it.isSynthetic }
            ?.take(8).orEmpty()
        val pairs = fields.joinToString(",") { f ->
            runCatching { f.isAccessible = true; "${f.name}=${f.getInt(pi6)}" }.getOrElse { "${f.name}=?" }
        }
        "notify[$pairs]"
    }.getOrElse { "notify[?]" }

    /** 诊断用：本地 attrBuf 里评论列表的 m/i/r/s/d 摘要（判断是「库里没了」还是「条件不满足」）。 */
    fun describeCommentList(info: Any?): String = runCatching {
        val attr = snsAttrBuf(info)
        val list = commentList(info)
        val head = list.take(5).joinToString(";") { c ->
            val m = commentSvrId(c)
            val i = readIntField(c, "i")
            val r = readField(c, "r")
            val s = readIntField(c, "s")
            val d = commentAuthor(c)
            "m=$m i=$i r=$r s=$s d=$d"
        }
        "attrLen=${attr?.size ?: -1} size=${list.size} [$head]"
    }.getOrElse { "comments[error]" }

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

    /** 删除通知确认：p4.hk().K1(snsId, commentId, 9) 非 null。解析失败时视为不确认。 */
    fun confirmCommentDelete(snsId: Long, commentId: Int): Boolean {
        if (methodCommentStorageGetter.isPlaceholder || methodCommentDeleteConfirm.isPlaceholder) {
            WeLogger.w(TAG, "评论删除确认方法未解析，跳过拦截")
            return false
        }
        return runCatching {
            val storage = methodCommentStorageGetter.method.invoke(null) ?: return false
            methodCommentDeleteConfirm.method.invoke(storage, snsId, commentId.toLong(), NOTIFY_TYPE_COMMENT_DELETE) != null
        }.getOrElse {
            WeLogger.w(TAG, "评论删除确认调用失败", it)
            false
        }
    }

    // ── UI 本地删除队列（ImproveDataUIC.u 静态 List<Long>） ───────────────────

    private val uicQueueField: Field? by lazy {
        runCatching {
            CLS_IMPROVE_UIC.toClass().getDeclaredField("u").apply { isAccessible = true }
        }.getOrNull()
    }

    fun uiDeleteQueueContains(snsId: Long): Boolean {
        val f = uicQueueField ?: return false
        return runCatching {
            val list = f.get(null) as? List<*> ?: return false
            list.contains(snsId)
        }.getOrElse { false }
    }

    // ── 渲染层辅助：view.tag → localId → SnsInfo ──────────────────────────────

    /** 每个 tag 类的「int 字段 b」反射结果缓存，避免反复遍历。 */
    private val tagLocalIdFields = HashMap<Class<*>, Field?>()

    /** localId → SnsInfo 的短缓存：滚动时同一 item 会反复绑定，避免每次翻查库。 */
    private val localIdCache = object : LinkedHashMap<Int, Any?>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Any?>?): Boolean = size > 200
    }

    /**
     * 8.0.80 时间线 item 的 view.tag 是包装对象，其 int 字段 b = 本地 rowid。
     * 不依赖混淆后的包装类名（v2.2 曾按固定类名判定，该类名在 8.0.80 上不存在，导致角标永不挂），
     * 按「非系统类 + 有 int 字段 b」宽松判定，用 [localIdCache] 兜住滚动时的查库。
     */
    fun snsInfoFromTag(tag: Any?): Any? {
        if (tag == null) return null
        val cls = tag.javaClass
        if (cls.isPrimitive || cls.name.startsWith("java.") || cls.name.startsWith("android.")) return null
        val field = synchronized(tagLocalIdFields) {
            tagLocalIdFields.getOrPut(cls) {
                runCatching {
                    cls.getDeclaredField("b").takeIf { it.type == Int::class.javaPrimitiveType }
                        ?.apply { isAccessible = true }
                }.getOrNull()
            }
        } ?: return null
        val localId = runCatching { field.getInt(tag) }.getOrNull() ?: return null
        if (localId <= 0) return null
        synchronized(localIdCache) { localIdCache[localId]?.let { return it } }
        val info = WeMomentsApi.getSnsInfoByLocalId(localId)
        synchronized(localIdCache) { localIdCache[localId] = info }
        return info
    }

    /** 旧流评论渲染 E 的 args[6]（lu/ou 包装）字段 a = SnsInfo。 */
    fun snsInfoFromCommentWrapper(wrapper: Any?): Any? = readField(wrapper, "a")

    /** 新流评论渲染的 args[0]（cl4.p）：Y0() → SnsInfo，getCommentList() → List<jj6>。 */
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
            "契约解析: f3.L=${!methodCommentDeleteNotify.isPlaceholder} f3.R=${!methodMomentDeleteNotify.isPlaceholder} " +
                "getView=${!methodAdapterGetView.isPlaceholder} E=${!methodBaseItemCommentRender.isPlaceholder} " +
                "improveJ=${!methodImproveCommentRenderJ.isPlaceholder} improveK=${!methodImproveCommentRenderK.isPlaceholder} " +
                "confirm=${!methodCommentDeleteConfirm.isPlaceholder}"
        )
    }
}