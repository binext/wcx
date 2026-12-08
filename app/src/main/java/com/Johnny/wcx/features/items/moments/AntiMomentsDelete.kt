package com.Johnny.wcx.features.items.moments

import android.content.ContentValues
import android.os.Looper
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
import org.json.JSONObject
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
    internal const val SELF_DELETE_MARKER = "[自己删除]"
    private val ownDeleteRequests = LruCache<Pair<String, Long>, Long>(128)
    private val ownRetained = LruCache<Pair<String, Long>, Boolean>(128)

    private val methodQueueOwnDeletion by dexMethod(allowFailure = true) {
        searchPackages("com.tencent.mm.plugin.sns.model")
        matcher {
            paramTypes("long")
            returnType("void")
            usingEqStrings("addDelItem", "com.tencent.mm.plugin.sns.model.SnsAsyncQueueMgr")
        }
    }

    private val methodDeleteByLocalId by dexMethod(allowFailure = true) {
        searchPackages("com.tencent.mm.plugin.sns.storage")
        matcher {
            paramTypes("int")
            returnType("boolean")
            usingEqStrings("deleteByLocalId localId:%s", "com.tencent.mm.plugin.sns.storage.SnsInfoStorage")
        }
    }

    private val methodDeleteBySnsId by dexMethod(allowFailure = true) {
        searchPackages("com.tencent.mm.plugin.sns.storage")
        matcher {
            paramTypes("long")
            returnType("boolean")
            usingEqStrings("delete snsId:%s", "com.tencent.mm.plugin.sns.storage.SnsInfoStorage")
        }
    }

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
        installOwnMomentDeletion()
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

    private fun installOwnMomentDeletion() {
        if (!methodQueueOwnDeletion.isPlaceholder) methodQueueOwnDeletion.hookBefore {
            if (!AntiOwnMomentsDelete.isEnabled) return@hookBefore
            val snsId = args.getOrNull(0) as? Long ?: return@hookBefore
            val account = WeApi.selfWxId
            if (account.isNotBlank() && snsId != 0L && snsId != Long.MAX_VALUE) {
                ownDeleteRequests.put(account to snsId, android.os.SystemClock.elapsedRealtime())
            }
        }
        if (!methodDeleteByLocalId.isPlaceholder) methodDeleteByLocalId.hookBefore {
            if (!AntiOwnMomentsDelete.isEnabled || Looper.myLooper() != Looper.getMainLooper()) return@hookBefore
            val localId = args.getOrNull(0) as? Int ?: return@hookBefore
            val info = WeMomentsApi.getSnsInfoByLocalId(localId) ?: return@hookBefore
            val snsId = (info.reflekt().firstFieldOrNull { name = "field_snsId"; superclass() }
                ?.get() as? Long) ?: return@hookBefore
            if (retainOwnMoment(snsId, info, localDelete = true)) result = false
        }
        if (!methodDeleteBySnsId.isPlaceholder) methodDeleteBySnsId.hookBefore {
            if (!AntiOwnMomentsDelete.isEnabled) return@hookBefore
            val snsId = args.getOrNull(0) as? Long ?: return@hookBefore
            if (hasOwnDeleteRequest(WeApi.selfWxId, snsId) &&
                retainOwnMoment(snsId, WeMomentsApi.getSnsInfoBySnsId(snsId), localDelete = false)
            ) result = false
        }
    }

    private fun hasOwnDeleteRequest(account: String, snsId: Long): Boolean {
        val key = account to snsId
        if (ownRetained.get(key) == true) return true
        val queuedAt = ownDeleteRequests.get(key) ?: return false
        return android.os.SystemClock.elapsedRealtime() - queuedAt < 60_000L
    }

    private fun retainOwnMoment(snsId: Long, info: Any?, localDelete: Boolean): Boolean {
        if (!AntiOwnMomentsDelete.isEnabled || snsId == 0L || snsId == Long.MAX_VALUE) return false
        val account = WeApi.selfWxId
        if (account.isBlank() || WeMomentsApi.getOwnerWxId(info) != account || info == null) return false
        if (!localDelete && !hasOwnDeleteRequest(account, snsId)) return false
        val key = account to snsId
        ownRetained.put(key, true)
        if (readSourceType(info)?.and(2) == 2) retainedTimeline.put(key, true)
        recordIntercepted(account, listOf(snsId))
        if (logThrottled("own:$snsId", "已保留本机主动删除的动态 snsId=$snsId")) {
            scheduleSyncReadback(account, snsId)
        }
        return true
    }

    private fun snsExecSqlMethod(): java.lang.reflect.Method? {
        val method = AntiMomentCommentsDelete.snsExecSqlMethod()
        if (method == null || method.declaringClass.name != "com.tencent.mm.plugin.sns.storage.r2" ||
            method.name != "A" || !method.parameterTypes.contentEquals(arrayOf(String::class.java, String::class.java))
        ) {
            return null
        }
        return method
    }

    private fun installTimelineSourceProtection() {
        val method = snsExecSqlMethod() ?: run {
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
        ownRetained.evictAll()
        ownDeleteRequests.evictAll()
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
        val contentBytes = values.getAsByteArray("content")
        val alreadyIntercepted = contentBytes != null && snsId != null &&
            HostInfo.versionCode == WECHAT_8080_BUILD && wasIntercepted(selfWxId, snsId)
        val legacyUpdate = typeVal != null && typeVal in MomentsContentType.allTypeIds && sourceVal == 0
        if (!alreadyIntercepted && !legacyUpdate) return
        if (legacyUpdate && !protectTimeline) values.remove("sourceType")
        if (contentBytes == null) return

        val marker = if (snsId != null && AntiOwnMomentsDelete.isEnabled &&
            ownRetained.get(selfWxId to snsId) == true
        ) SELF_DELETE_MARKER else INTERCEPT_MARKER
        if (author == selfWxId && marker != SELF_DELETE_MARKER && alreadyIntercepted && !legacyUpdate) return
        val marked = markedContent(contentBytes, marker, allowMissingDescription = alreadyIntercepted) ?: return
        values.put("content", marked)
        if (snsId != null) recordIntercepted(selfWxId, listOf(snsId))
        WeLogger.i(TAG, "动态更新已添加拦截标识 snsId=$snsId")
    }

    private fun markRetainedMoment(account: String, snsId: Long, info: Any?) {
        if (!isActive || WeApi.selfWxId != account) return
        val owner = WeMomentsApi.getOwnerWxId(info)
        if (owner.isNullOrBlank()) return
        val marker = if (owner == account) {
            if (!AntiOwnMomentsDelete.isEnabled || ownRetained.get(account to snsId) != true) return
            SELF_DELETE_MARKER
        } else INTERCEPT_MARKER
        val content = WeMomentsApi.getContent(info)?.takeUnless { it.isEmpty() } ?: return
        val marked = markedContent(content, marker, allowMissingDescription = true) ?: return
        runCatching {
            val execSql = snsExecSqlMethod() ?: error("朋友圈 SQL 执行入口不可用")
            check(WeMomentsApi.replaceSnsContent(snsId, content, marked, execSql)) { "正文更新调用失败" }
            val persisted = hasInterceptMarker(WeMomentsApi.getContent(WeMomentsApi.getSnsInfoBySnsId(snsId)))
            WeLogger.i(TAG, "动态拦截标识回读 snsId=$snsId marker=$persisted")
        }.onFailure {
            WeLogger.w(TAG, "动态拦截标识写入失败 snsId=$snsId", it)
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
        if (owner == selfWxId) return retainOwnMoment(snsId, info, localDelete = false)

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
            val readbackTimes = if (commentId == null) listOf(300L, 5_000L, 25_000L) else listOf(5_000L, 25_000L)
            for (millis in readbackTimes) {
                delay(millis - elapsed)
                elapsed = millis
                if (WeApi.selfWxId != account) return@launch

                val info = WeMomentsApi.getSnsInfoBySnsId(snsId)
                val details = if (commentId == null) {
                    markRetainedMoment(account, snsId, info)
                    if (millis < 1_000L) continue
                    val sourceType = info?.let(::readSourceType)
                    " sourceType=${sourceType ?: "unknown"} sourceBit2=${sourceType?.let { it and 2 != 0 } ?: "unknown"}"
                } else {
                    val present = info?.let { AntiMomentCommentsDelete.hasSyncedComment(it, commentId) }
                    " commentId=$commentId attrBufComment=${present ?: "unknown"}"
                }
                val row = if (info == null) "missing_or_unreadable" else "present"
                WeLogger.i(TAG, "删除通知回读 +${millis / 1_000}s snsId=$snsId row=$row$details")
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
        if (logThrottled("delete:$snsId", "已阻止 SnsInfo 删除 snsId=$snsId") &&
            HostInfo.versionCode == WECHAT_8080_BUILD
        ) {
            scheduleSyncReadback(selfWxId, snsId)
        }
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
            description != null && containsInterceptMarker(description)
        }.getOrDefault(false)
    }

    internal fun containsInterceptMarker(text: String): Boolean =
        text.contains(INTERCEPT_MARKER) || text.startsWith(SELF_DELETE_MARKER)

    private fun markedContent(content: ByteArray, marker: String, allowMissingDescription: Boolean): ByteArray? = runCatching {
        val proto = WeProtoData.fromMessageBytes(content)
        val json = proto.toJsonObject()
        val field = "5"
        if (!json.has(field)) {
            if (!allowMissingDescription) return null
            val description = WeProtoData.fromJsonObject(JSONObject().put(field, marker))
            return content + description.toMessageBytes()
        }
        val text = json.opt(field) as? String ?: return null
        if (containsInterceptMarker(text)) return null
        if (!proto.setLenUtf8(5, 0, "$marker $text ")) return null
        proto.toMessageBytes()
    }.onFailure { WeLogger.w(TAG, "动态正文标识处理失败", it) }.getOrNull()
}


@Feature(name = "防删自己的动态", categories = ["朋友圈"], description = "配合朋友圈防撤回，保留本账号主动删除的动态（微信 8.0.80）")
object AntiOwnMomentsDelete : SwitchFeature()
