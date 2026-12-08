package com.Johnny.wcx.features.items.moments

import android.content.ContentValues
import android.util.LruCache
import com.Johnny.wcx.dexkit.abc.IResolveDex
import com.Johnny.wcx.dexkit.dsl.dexMethod
import com.Johnny.wcx.features.api.core.WeApi
import com.Johnny.wcx.features.api.core.WeDatabaseListenerApi
import com.Johnny.wcx.features.api.net.WeProtoData
import com.Johnny.wcx.features.api.ui.WeMomentsApi
import com.Johnny.wcx.features.core.Feature
import com.Johnny.wcx.features.core.SwitchFeature
import com.Johnny.wcx.preferences.WePrefs
import com.Johnny.wcx.utils.HostInfo
import com.Johnny.wcx.utils.WeLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import dev.ujhhgtg.reflekt.reflekt

/** 保留收到删除通知前已能查看的他人动态。 */
@Feature(name = "朋友圈防撤回", categories = ["朋友圈"], description = "拦截他人朋友圈删除并添加标记")
object AntiMomentsDelete : SwitchFeature(), IResolveDex,
    WeDatabaseListenerApi.IUpdateListener,
    WeDatabaseListenerApi.IDeleteFilter {

    private const val TAG = "AntiMomentsDelete"
    private const val TBL_SNS_INFO = "SnsInfo"
    internal const val WECHAT_8080_BUILD = 3220L
    const val INTERCEPT_MARKER = "[拦截删除]"

    private val methodSyncDeleteMoment by dexMethod(allowFailure = true) {
        searchPackages("com.tencent.mm.plugin.sns.model")
        matcher {
            paramCount = 6
            returnType("boolean")
            usingEqStrings("processSnsDelAction", "com.tencent.mm.plugin.sns.model.NetSceneSnsSync")
        }
    }

    private val interceptedIdsLock = Any()
    // 删除回调可能处在写事务内，只读取之前取得的作者。
    private val momentAuthors = LruCache<Pair<String, Long>, String>(512)
    private val retainedTimeline = LruCache<Pair<String, Long>, Boolean>(512)
    private val clearTimelineSourceSql = Regex(
        """^(\s*UPDATE\s+SnsInfo\s+SET\s+sourceType\s*=\s*sourceType\s*&\s*)-3(?=\s+WHERE\b)""",
        RegexOption.IGNORE_CASE,
    )
    private val snsIdSelection = Regex("""^\s*snsId\s*=\s*\?\s*$""", RegexOption.IGNORE_CASE)

    private fun interceptedIdsKey(wxId: String) = "moments_intercepted_sns_ids_$wxId"

    internal fun wasIntercepted(wxId: String, snsId: Long): Boolean {
        if (wxId.isBlank() || snsId == 0L) return false
        return synchronized(interceptedIdsLock) {
            snsId.toString() in WePrefs.getStringSetOrDef(interceptedIdsKey(wxId), emptySet())
        }
    }

    private fun recordIntercepted(wxId: String, snsIds: Collection<Long>) {
        if (wxId.isBlank() || snsIds.isEmpty()) return
        runCatching {
            synchronized(interceptedIdsLock) {
                val key = interceptedIdsKey(wxId)
                val previous = WePrefs.getStringSetOrDef(key, emptySet())
                val updated = previous + snsIds.filter { it != 0L }.map { it.toString() }
                if (updated.size != previous.size) WePrefs.putStringSet(key, updated)
            }
        }.onFailure { WeLogger.w(TAG, "failed to persist intercepted snsIds=$snsIds", it) }
    }

    /** 同一条删除的重复日志节流（微信会重试删除）。 */
    private val readbackScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val deleteLoggedAt = mutableMapOf<String, Long>()

    override fun onEnable() {
        WeDatabaseListenerApi.addListener(this, modifiesUpdateValues = true)
        if (HostInfo.versionCode != WECHAT_8080_BUILD) return
        if (methodSyncDeleteMoment.isPlaceholder) {
            WeLogger.w(TAG, "微信 8.0.80 动态删除通知入口未找到")
            return
        }
        methodSyncDeleteMoment.hookBefore {
            val snsId = args.getOrNull(2) as? Long ?: return@hookBefore
            if (retainSyncedMoment(snsId)) result = true
        }
        installTimelineSourceProtection()
        WeLogger.i(TAG, "已安装动态删除通知：${methodSyncDeleteMoment.method.name}")
    }

    private fun installTimelineSourceProtection() {
        val method = AntiMomentCommentsDelete.snsExecSqlMethod()
        if (method == null || method.declaringClass.name != "com.tencent.mm.plugin.sns.storage.r2" ||
            method.name != "A" || !method.parameterTypes.contentEquals(arrayOf(String::class.java, String::class.java))
        ) {
            WeLogger.w(TAG, "朋友圈来源位保护未安装：SQL 执行入口不匹配")
            return
        }
        method.hookBefore {
            if (args.getOrNull(0) != TBL_SNS_INFO) return@hookBefore
            val sql = args.getOrNull(1) as? String ?: return@hookBefore
            val clear = clearTimelineSourceSql.find(sql) ?: return@hookBefore
            val account = WeApi.selfWxId
            if (account.isBlank()) return@hookBefore
            val ids = retainedTimeline.snapshot().keys.filter { it.first == account }.map { it.second }
            if (ids.isEmpty()) return@hookBefore
            // 微信仍按原 WHERE 更新，只对已经拦截的动态保留来源位。
            val mask = "CASE WHEN snsId IN (${ids.joinToString()}) THEN -1 ELSE -3 END"
            args[1] = sql.replaceRange(clear.range, clear.groupValues[1] + mask)
            WeLogger.d(TAG, "朋友圈清理 SQL 保留已拦截动态的时间线来源位")
        }
        WeLogger.i(TAG, "已安装朋友圈来源位保护")
    }

    override fun onDisable() {
        WeDatabaseListenerApi.removeListener(this)
        momentAuthors.evictAll()
        retainedTimeline.evictAll()
        synchronized(deleteLoggedAt) { deleteLoggedAt.clear() }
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
                TBL_SNS_INFO -> handleSnsRecord(values, whereClause, whereArgs)
            }
        } catch (ex: Throwable) {
            WeLogger.e(TAG, "拦截处理异常", ex)
        }
    }

    private fun handleSnsRecord(values: ContentValues, whereClause: String?, whereArgs: Array<String>?) {
        val snsId = values.getAsLong("snsId") ?: singleSnsId(whereClause, whereArgs)
        val selfWxId = WeApi.selfWxId
        val author = values.getAsString("userName")
        if (snsId != null && snsId != 0L && selfWxId.isNotBlank() && !author.isNullOrBlank()) {
            momentAuthors.put(selfWxId to snsId, author)
        }
        val typeVal = values.get("type") as? Int
        // sourceType 缺失时按 0（服务端下发/他人内容）处理：
        // 之前要求它必须存在，微信只回写部分列时整类删除就被漏掉了。
        val sourceVal = values.get("sourceType") as? Int ?: 0
        WeLogger.d(TAG, "update SnsInfo: type=$typeVal sourceType=$sourceVal keys=${values.keySet()}")

        val protectTimeline = snsId != null && retainedTimeline.get(selfWxId to snsId) == true
        if (protectTimeline && values.containsKey("sourceType") && sourceVal and 2 == 0) {
            values.put("sourceType", sourceVal or 2)
        }
        if (typeVal == null) return
        if (!MomentsContentType.allTypeIds.contains(typeVal)) {
            WeLogger.i(TAG, "未处理 type=$typeVal（不在已知内容类型表，sourceType=$sourceVal）")
            return
        }
        if (sourceVal != 0) return

        val kindName = MomentsContentType.fromId(typeVal)?.displayName ?: "Unknown[$typeVal]"

        // 移除来源
        if (!protectTimeline) values.remove("sourceType")

        // 注入水印
        val contentBytes = values.getAsByteArray("content")
        if (contentBytes != null) {
            try {
                val proto = WeProtoData.fromMessageBytes(contentBytes)
                if (appendWatermark(proto, 5)) {
                    values.put("content", proto.toMessageBytes())
                    if (snsId != null) recordIntercepted(selfWxId, listOf(snsId))
                    WeLogger.i(TAG, "intercepted: [$kindName], marker injected sns=$snsId")
                }
            } catch (e: Exception) {
                WeLogger.e(TAG, "failed to handle moments protobuf", e)
            }
        }
    }

    private fun retainSyncedMoment(snsId: Long): Boolean {
        if (snsId == 0L || snsId == Long.MAX_VALUE) return false
        val selfWxId = WeApi.selfWxId
        if (selfWxId.isBlank()) return false

        // 在通知处理开始前读取已存在的动态，数据库写回调中只用缓存。
        val info = WeMomentsApi.getSnsInfoBySnsId(snsId)
        val owner = WeMomentsApi.getOwnerWxId(info)?.takeIf(String::isNotBlank)
        if (owner == null) {
            logThrottled("sync-missing:$snsId", "动态删除通知未匹配本地动态 snsId=$snsId")
            return false
        }
        momentAuthors.put(selfWxId to snsId, owner)
        if (owner == selfWxId) return false

        if (info != null && readSourceType(info)?.and(2) == 2) {
            retainedTimeline.put(selfWxId to snsId, true)
        }
        recordIntercepted(selfWxId, listOf(snsId))
        if (logThrottled("sync:$snsId", "已阻止动态删除通知进入时间线移除流程 snsId=$snsId")) {
            scheduleSyncReadback(selfWxId, snsId)
        }
        return true
    }

    private fun readSourceType(info: Any): Int? = info.reflekt().firstFieldOrNull {
        name = "field_sourceType"
        superclass()
    }?.get() as? Int

    // 同步回调结束后再读取，覆盖下拉刷新和重新进入朋友圈的常见时间窗口。
    internal fun scheduleSyncReadback(account: String, snsId: Long, commentId: Int? = null) {
        readbackScope.launch {
            var elapsed = 0L
            for (seconds in listOf(5L, 25L)) {
                delay((seconds - elapsed) * 1_000L)
                elapsed = seconds
                if (WeApi.selfWxId != account) return@launch

                val info = WeMomentsApi.getSnsInfoBySnsId(snsId)
                val details = if (commentId == null) {
                    val sourceType = info?.let(::readSourceType)
                    " sourceType=${sourceType ?: "unknown"} sourceBit2=${sourceType?.let { it and 2 != 0 } ?: "unknown"}"
                } else {
                    val present = info?.let { AntiMomentCommentsDelete.hasSyncedComment(it, commentId) }
                    " commentId=$commentId attrBufComment=${present ?: "unknown"}"
                }
                val row = if (info == null) "missing_or_unreadable" else "present"
                WeLogger.i(TAG, "删除通知回读 +${seconds}s snsId=$snsId row=$row$details")
            }
        }
    }

    override fun allowDelete(table: String, whereClause: String?, whereArgs: Array<String>?): Boolean {
        if (table != TBL_SNS_INFO) return true
        val snsId = singleSnsId(whereClause, whereArgs) ?: return true
        if (snsId == 0L || snsId == Long.MAX_VALUE) return true
        val selfWxId = WeApi.selfWxId
        if (selfWxId.isBlank()) return true
        val owner = momentAuthors.get(selfWxId to snsId) ?: return true
        if (owner == selfWxId) return true

        recordIntercepted(selfWxId, listOf(snsId))
        logThrottled("delete:$snsId", "已阻止 SnsInfo 删除 snsId=$snsId")
        return false
    }

    internal fun singleSnsId(whereClause: String?, whereArgs: Array<String>?): Long? =
        whereArgs?.singleOrNull()?.takeIf { snsIdSelection.matches(whereClause.orEmpty()) }?.toLongOrNull()

    /** 微信可能重复下发删除通知，每条动态的同类日志最多每分钟一条。 */
    private fun logThrottled(key: String, message: String): Boolean {
        synchronized(deleteLoggedAt) {
            val now = android.os.SystemClock.elapsedRealtime()
            val last = deleteLoggedAt[key]
            if (last != null && now - last < 60_000L) return false
            if (deleteLoggedAt.size >= 200) deleteLoggedAt.clear()
            deleteLoggedAt[key] = now
        }
        WeLogger.i(TAG, message)
        return true
    }

    internal fun hasInterceptMarker(content: ByteArray?): Boolean {
        if (content == null) return false
        return runCatching {
            val description = WeProtoData.fromMessageBytes(content).toJsonObject().opt("5") as? String
            description?.contains(INTERCEPT_MARKER) == true
        }.getOrDefault(false)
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
