package com.Johnny.wcx.features.items.moments

import android.content.ContentValues
import com.Johnny.wcx.dexkit.abc.IResolveDex
import com.Johnny.wcx.dexkit.dsl.dexMethod
import com.Johnny.wcx.features.api.core.WeDatabaseApi
import com.Johnny.wcx.features.api.core.WeDatabaseListenerApi
import com.Johnny.wcx.features.api.net.WeProtoData
import com.Johnny.wcx.features.api.ui.WeMomentsApi
import com.Johnny.wcx.features.core.Feature
import com.Johnny.wcx.features.core.SwitchFeature
import com.Johnny.wcx.utils.WeLogger
import h.Hchat.hooks.api.core.WeChatApis

/**
 * 朋友圈防撤回。
 *
 * 三条路径都要拦，缺一条就会「有时拦得住、有时拦不住」：
 * 0. **通知层**：微信收到「朋友删除动态」的同步指令后，由同步响应处理器执行删除动作。
 *    在进入该动作前判定作者，他人动态直接跳过整段处理（库里不改标记、界面不移除）；
 *    自己的动态照常放过。这条是主路径，另外两条只是兜底。
 * 1. **update**：微信回写 SnsInfo 把 sourceType 置 1（相当于标记删除）→ 移除 sourceType 并注入标记。
 * 2. **delete**：微信直接 `DELETE FROM SnsInfo WHERE snsId=?` →
 *    通过 [WeDatabaseListenerApi.IDeleteFilter] 在删除前查这一行的作者，他人内容直接拦下
 *    （result 置 0，行留在库里）；自己手动删自己的动态照常放过。
 */
@Feature(name = "朋友圈防撤回", categories = ["朋友圈"], description = "拦截他人朋友圈删除并添加标记")
object AntiMomentsDelete : SwitchFeature(),
    WeDatabaseListenerApi.IUpdateListener,
    WeDatabaseListenerApi.IDeleteFilter,
    WeDatabaseListenerApi.IInsertValueFilter,
    IResolveDex {

    private const val TAG = "AntiMomentsDelete"
    private const val TBL_SNS_INFO = "SnsInfo"
    const val INTERCEPT_MARKER = "[拦截删除]"

    /** 已拦下的动态，供朋友圈界面判断是否加胶囊。 */
    private val interceptedSnsIds: MutableSet<Long> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    @Volatile
    private var lastInsertKeys: String = ""

    fun markIntercepted(snsId: Long) {
        if (snsId != 0L) interceptedSnsIds.add(snsId)
    }

    fun isIntercepted(snsId: Long): Boolean = interceptedSnsIds.contains(snsId)

    /** 同一条删除的重复日志节流（微信会重试删除）。 */
    private val deleteLoggedAt = mutableMapOf<String, Long>()

    /**
     * 同步响应里的「动态删除」处理器：参数为（同步对象, 指令对象, snsId, 指令序号, 字符串, 回调）。
     * 锚点用方法内引用的两句日志串定位，不依赖混淆后的类名与方法名。
     */
    private val methodProcessSnsDelAction by dexMethod(allowFailure = true) {
        matcher {
            usingEqStrings("processSnsDelAction", "com.tencent.mm.plugin.sns.model.NetSceneSnsSync")
        }
    }

    override fun onEnable() {
        WeDatabaseListenerApi.addListener(this)
        installSyncDeleteHook()
        WeLogger.i(TAG, "enabled（通知层 + update + insert + delete 四路拦截）")
    }

    override fun onDisable() {
        WeDatabaseListenerApi.removeListener(this)
        deleteLoggedAt.clear()
    }

    // ── 通知层路径 ───────────────────────────────────────────

    /**
     * 挂同步响应里的「动态删除」处理器。
     *
     * 只做一件事：判定这条动态是不是别人的。是别人的就跳过整段删除处理；
     * 拿不到依据（查不到 SnsInfo / 作者为空 / 当前账号未知 / 是自己的）一律放行，
     * 宁可漏拦，也不能把用户自己的删除卡住。
     */
    private fun installSyncDeleteHook() {
        if (methodProcessSnsDelAction.isPlaceholder) {
            WeLogger.w(TAG, "删除通知锚点未解析，通知层拦截不可用")
            return
        }
        methodProcessSnsDelAction.hookBefore {
            val longs = longArgs(args)
            val snsId = pickDeletedSnsId(args)
            val info = snsId?.let { WeMomentsApi.getSnsInfoBySnsId(it) }
            val author = info?.let { WeMomentsApi.getOwnerWxId(it) }.orEmpty()
            val self = currentWxId()
            WeLogger.i(
                TAG,
                "sync-del probe longs=$longs sns=$snsId info=${info != null} author=$author self=${self.isNotBlank()}"
            )
            if (snsId == null) return@hookBefore
            if (author.isBlank()) {
                logThrottled("sync-noauthor:$snsId", "删除通知：作者取不到，放过 sns=$snsId")
                return@hookBefore
            }
            if (self.isBlank()) {
                logThrottled("sync-noself", "删除通知：当前账号未知，放过 sns=$snsId")
                return@hookBefore
            }
            if (author == self) {
                logThrottled("sync-self:$snsId", "删除通知：自己的动态，放过 sns=$snsId")
                return@hookBefore
            }
            result = true
            markIntercepted(snsId)
            WeLogger.i(TAG, "sync-del blocked sns=$snsId author=$author")
        }
        WeLogger.i(TAG, "删除通知 hook 已安装: processSnsDelAction")
    }

    /** 处理器参数里的两个 long 原值，仅用于日志定位。 */
    internal fun longArgs(args: Array<Any?>): List<Long> =
        listOf(2, 3).mapNotNull { (args.getOrNull(it) as? Long) }

    /**
     * 从处理器参数里认出被删的 snsId。
     *
     * 签名里有两个 long（snsId 与时间），snsId 恒为负、时间恒为正，据此取负值那一个。
     * 命中存储只用于日志标注，不作为拦截前提——否则查询接口一时读不到就会静默放过。
     */
    internal fun pickDeletedSnsId(args: Array<Any?>): Long? =
        longArgs(args).firstOrNull { it < 0L }

    /**
     * 通知层判定：该动态属于他人时返回作者，其余情况返回 null（表示放行）。
     * 供本功能与「朋友圈评论防撤回」共用。
     */
    internal fun foreignAuthorOrNull(info: Any?, snsId: Long): String? {
        val author = WeMomentsApi.getOwnerWxId(info).orEmpty()
        if (author.isBlank()) {
            logThrottled("sync-noauthor:$snsId", "删除通知：作者为空，放过 sns=$snsId")
            return null
        }
        val self = currentWxId()
        if (self.isBlank()) {
            logThrottled("sync-noself", "删除通知：当前账号未知，放过 sns=$snsId")
            return null
        }
        if (author == self) {
            logThrottled("sync-self:$snsId", "删除通知：自己的动态，放过 sns=$snsId")
            return null
        }
        return author
    }

    // ── insert 路径 ───────────────────────────────────────────

    /**
     * 整行回写走 `insertWithOnConflict(CONFLICT_REPLACE)`，没有 whereClause，
     * 只能靠 values 里的 snsId 回查旧行。评论恢复挂在这里。
     */
    override fun beforeInsert(table: String, values: ContentValues) {
        if (table != TBL_SNS_INFO) return
        val keys = values.keySet().sorted().toString()
        if (keys != lastInsertKeys) {
            lastInsertKeys = keys
            WeLogger.i(TAG, "insert SnsInfo keys=$keys")
        }
        AntiMomentCommentsDelete.restoreCommentsInAttrBuf(values, null, null)
    }

    // ── update 路径 ───────────────────────────────────────────

    override fun onUpdate(
        table: String,
        values: ContentValues,
        whereClause: String?,
        whereArgs: Array<String>?,
        conflictAlgorithm: Int
    ) {
        try {
            when (table) {
                TBL_SNS_INFO -> {
                    AntiMomentCommentsDelete.restoreCommentsInAttrBuf(values, whereClause, whereArgs)
                    handleSnsRecord(values)
                }
            }
        } catch (ex: Throwable) {
            WeLogger.e(TAG, "拦截处理异常", ex)
        }
    }

    private fun ContentValues.snsIdOrNull(): Long? {
        for (name in listOf("snsId", "field_snsId")) {
            val value = runCatching { getAsLong(name) }.getOrNull() ?: continue
            if (value != 0L) return value
        }
        return null
    }

    private fun handleSnsRecord(values: ContentValues) {
        val typeVal = values.get("type") as? Int
        // sourceType 缺失时按 0（服务端下发/他人内容）处理：
        // 之前要求它必须存在，微信只回写部分列时整类删除就被漏掉了。
        val sourceVal = values.get("sourceType") as? Int ?: 0
        logThrottled(
            "upd:$typeVal:$sourceVal:${values.keySet().sorted()}",
            "update SnsInfo type=$typeVal sourceType=$sourceVal keys=${values.keySet().sorted()}",
        )

        if (typeVal == null) return
        if (!MomentsContentType.allTypeIds.contains(typeVal)) {
            WeLogger.i(TAG, "未处理 type=$typeVal（不在已知内容类型表，sourceType=$sourceVal）")
            return
        }
        if (sourceVal != 0) return

        val kindName = MomentsContentType.fromId(typeVal)?.displayName ?: "Unknown[$typeVal]"

        // 移除来源
        values.remove("sourceType")

        values.snsIdOrNull()?.let { markIntercepted(it) }

        // 注入水印
        val contentBytes = values.getAsByteArray("content")
        if (contentBytes != null) {
            try {
                val proto = WeProtoData.fromMessageBytes(contentBytes)
                if (appendWatermark(proto, 5)) {
                    values.put("content", proto.toMessageBytes())
                    WeLogger.i(TAG, "intercepted: [$kindName], marker injected")
                }
            } catch (e: Exception) {
                WeLogger.e(TAG, "failed to handle moments protobuf", e)
            }
        }
    }

    // ── delete 路径 ───────────────────────────────────────────

    /**
     * 删除前判定：只有「他人内容」才拦。
     *
     * whereClause 为空（整表清空 / 库重建）一律放过——拦下来会直接影响登录与缓存清理。
     * 查不到作者时也放过（宁可漏拦，不能把用户正常删除卡死）。
     */
    override fun allowDelete(table: String, whereClause: String?, whereArgs: Array<String>?): Boolean {
        if (table != TBL_SNS_INFO) return true
        if (whereClause.isNullOrBlank()) return true
        if (!runCatching { WeDatabaseApi.isReady }.getOrDefault(false)) return true

        val selfWxId = currentWxId()
        if (selfWxId.isEmpty()) return true

        val authors = queryAuthors(whereClause, whereArgs)
        if (authors.isEmpty()) {
            logThrottled("unknown:$whereClause:${whereArgs?.joinToString()}", "delete SnsInfo 查不到作者，放过: where=$whereClause args=${whereArgs?.joinToString()}")
            return true
        }
        if (authors.all { it == selfWxId }) {
            logThrottled("self:$whereClause:${whereArgs?.joinToString()}", "delete SnsInfo 自己的动态，放过: where=$whereClause")
            return true
        }
        logThrottled(
            "other:$whereClause:${whereArgs?.joinToString()}",
            "拦截他人朋友圈删除: where=$whereClause args=${whereArgs?.joinToString()} authors=$authors"
        )
        return false
    }

    private fun queryAuthors(whereClause: String, whereArgs: Array<String>?): List<String> {
        // SnsInfo 只在 SnsMicroMsg.db，主库查会直接报 no such table
        val fromSnsDb = WeMomentsApi.querySnsDb(
            "SELECT userId FROM $TBL_SNS_INFO WHERE $whereClause",
            whereArgs,
        ).mapNotNull { (it["userId"] as? String)?.takeIf { name -> name.isNotBlank() } }
        if (fromSnsDb.isNotEmpty()) return fromSnsDb.distinct()
        return queryAuthorsFromMainDb(whereClause, whereArgs)
    }

    private fun queryAuthorsFromMainDb(whereClause: String, whereArgs: Array<String>?): List<String> = runCatching {
        val args = (whereArgs ?: emptyArray()) as Array<Any>
        WeDatabaseApi.rawQuery("SELECT userId FROM $TBL_SNS_INFO WHERE $whereClause", args).use { c ->
            val idx = c.getColumnIndex("userId")
            if (idx < 0) {
                WeLogger.w(TAG, "SnsInfo 没有 userId 列，无法判定作者")
                return@use emptyList<String>()
            }
            val out = mutableListOf<String>()
            while (c.moveToNext()) {
                c.getString(idx)?.takeIf { it.isNotBlank() }?.let { out += it }
            }
            out.distinct()
        }
    }.getOrElse {
        WeLogger.w(TAG, "查询 SnsInfo 作者失败: ${it.message}")
        emptyList()
    }

    internal fun currentWxId(): String {
        // 账号层直接读内存，避免在同步线程上查库；读不到再退回 SQL。
        val fromApi = runCatching { WeChatApis.account()?.selfWxId()?.trim().orEmpty() }
            .getOrDefault("")
        if (fromApi.isNotEmpty()) return fromApi
        return runCatching {
            WeDatabaseApi.rawQuery("SELECT username FROM userinfo LIMIT 1", arrayOf<Any>()).use { c ->
                if (c.moveToFirst()) c.getString(0).orEmpty() else ""
            }
        }.getOrDefault("")
    }

    /** 同一条删除微信会反复重试，日志按 60 秒节流。 */
    private fun logThrottled(key: String, message: String) {
        val now = System.currentTimeMillis()
        val last = deleteLoggedAt[key] ?: 0L
        if (now - last < 60_000L) return
        deleteLoggedAt[key] = now
        if (deleteLoggedAt.size > 200) deleteLoggedAt.clear()
        WeLogger.i(TAG, message)
    }

    private fun appendWatermark(proto: WeProtoData, fieldNumber: Int): Boolean {
        try {
            val json = proto.toJsonObject()
            val key = fieldNumber.toString()

            if (!json.has(key)) return false

            val currentVal = json.get(key)

            if (currentVal is String) {
                if (currentVal.contains(INTERCEPT_MARKER)) {
                    return false
                }
                val newVal = "$INTERCEPT_MARKER $currentVal "
                proto.setLenUtf8(fieldNumber, 0, newVal)
                return true
            }
        } catch (e: Exception) {
            WeLogger.e(TAG, "注入标记失败", e)
        }
        return false
    }
}
