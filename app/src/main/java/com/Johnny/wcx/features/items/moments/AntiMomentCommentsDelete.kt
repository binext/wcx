package com.Johnny.wcx.features.items.moments

import android.content.ContentValues
import android.database.Cursor
import android.util.Base64
import android.util.LruCache
import de.robv.android.xposed.XC_MethodHook
import dev.ujhhgtg.reflekt.reflekt
import dev.ujhhgtg.reflekt.utils.Modifiers
import dev.ujhhgtg.reflekt.utils.isBuiltin
import com.Johnny.wcx.dexkit.abc.IResolveDex
import com.tencent.mm.protocal.protobuf.SnsObject
import com.Johnny.wcx.dexkit.dsl.dexConstructor
import com.Johnny.wcx.dexkit.dsl.dexMethod
import com.Johnny.wcx.features.api.core.WeApi
import com.Johnny.wcx.features.api.core.WeDatabaseListenerApi
import com.Johnny.wcx.features.api.net.models.protobuf.SnsCommentActionProto
import com.Johnny.wcx.features.api.ui.WeMomentsApi
import com.Johnny.wcx.features.core.Feature
import com.Johnny.wcx.features.core.SwitchFeature
import com.Johnny.wcx.features.items.moments.AntiMomentCommentsDelete.INTERCEPTED_FLAG
import com.Johnny.wcx.features.items.moments.AntiMomentCommentsDelete.INTERCEPT_MARKER
import com.Johnny.wcx.preferences.WePrefs
import com.Johnny.wcx.utils.HostInfo
import com.Johnny.wcx.utils.WeLogger
import com.Johnny.wcx.utils.reflection.BString
import com.Johnny.wcx.utils.reflection.StrArr
import com.Johnny.wcx.utils.reflection.int
import org.json.JSONArray
import org.json.JSONObject
import java.util.LinkedList

@Feature(name = "朋友圈评论防撤回", categories = ["朋友圈"], description = "拦截朋友圈评论删除并添加标记")
object AntiMomentCommentsDelete : SwitchFeature(), IResolveDex, WeDatabaseListenerApi.IUpdateListener {

    private const val TAG = "AntiMomentCommentsDelete"

    // Bit 8 (value 256) — unused by WeChat; persists the "intercepted" state in the DB.
    private const val INTERCEPTED_FLAG = 256

    private const val SNS_COMMENT = "SnsComment"

    // Share the same marker string as the moments-level feature.
    private val INTERCEPT_MARKER get() = AntiMomentsDelete.INTERCEPT_MARKER

    private val methodSyncDeleteComment by dexMethod(allowFailure = true) {
        searchPackages("com.tencent.mm.plugin.sns.model")
        matcher {
            paramCount = 6
            returnType("boolean")
            usingEqStrings("processCommentDelAction", "com.tencent.mm.plugin.sns.model.NetSceneSnsSync")
        }
    }

    // 8.0.80 朋友圈删除评论请求使用操作码 4 / 6，参数含原评论。
    private val ctorCommentOperation by dexConstructor(throwOnFailure = false) {
        matcher {
            declaredClass("com.tencent.mm.plugin.sns.model.r2")
            paramTypes("long", "int", "gd5.mg6", "java.lang.Object")
            usingEqStrings("/cgi-bin/micromsg-bin/mmsnsobjectop")
        }
    }

    private data class CommentDeleteKey(val account: String, val snsId: Long, val commentId: Int)
    private data class RecentComment(val value: Any, val order: List<Int>, val capturedAt: Long)
    private data class RetainedPost(val order: List<Int>, val comments: Map<Int, Any>)

    private val localRequests = LruCache<CommentDeleteKey, RecentComment>(128)
    private val recentComments = LruCache<CommentDeleteKey, RecentComment>(128)
    private val retainedPosts = LruCache<Pair<String, Long>, RetainedPost>(128)
    private val syncDeleteLoggedAt = LruCache<Pair<CommentDeleteKey, String>, Long>(128)

    private fun retainedPostKey(account: String, snsId: Long) = "moments_retained_comments_v1_${account}_$snsId"

    private fun retainedPost(account: String, snsId: Long): RetainedPost = synchronized(retainedPosts) {
        val key = account to snsId
        retainedPosts.get(key)?.let { return@synchronized it }
        val saved = runCatching {
            val raw = WePrefs.getString(retainedPostKey(account, snsId)) ?: return@runCatching null
            val json = JSONObject(raw)
            val order = json.getJSONArray("order").let { ids -> List(ids.length(), ids::getInt) }
            val encoded = Base64.decode(json.getString("comments"), Base64.NO_WRAP)
            val comments = WeMomentsApi.parseSnsAttrBuf(encoded).CommentUserList.orEmpty()
                .mapNotNull { comment -> syncedCommentId(comment)?.takeIf { it != 0 }?.let { it to comment } }
                .toMap()
            WeLogger.d(TAG, "已加载持久化拦截评论 snsId=$snsId count=${comments.size}")
            RetainedPost(order, comments)
        }.onFailure { WeLogger.w(TAG, "读取持久化拦截评论失败 snsId=$snsId", it) }.getOrNull()
        (saved ?: RetainedPost(emptyList(), emptyMap())).also { retainedPosts.put(key, it) }
    }

    private fun retainComments(
        account: String,
        snsId: Long,
        order: List<Int>,
        comments: Map<Int, Any>,
    ): Boolean = synchronized(retainedPosts) {
        if (comments.isEmpty()) return@synchronized false
        val previous = retainedPost(account, snsId)
        val added = comments.filterKeys { it !in previous.comments }
        val mergedOrder = mergeCommentOrder(previous.order, order)
        if (added.isEmpty() && mergedOrder == previous.order) return@synchronized false
        saveRetainedPost(account, snsId, RetainedPost(mergedOrder, previous.comments + added))
        added.isNotEmpty()
    }

    private fun mergeCommentOrder(saved: List<Int>, snapshot: List<Int>): List<Int> {
        val observed = snapshot.distinct()
        val observedIds = observed.toSet()
        val lastShared = saved.lastOrNull(observedIds::contains) ?: return (saved + observed).distinct()
        val beforeAnchor = mutableMapOf<Int, List<Int>>()
        var missing = mutableListOf<Int>()
        // 快照中同时出现的评论按快照排序。只在旧记录中出现的评论靠最近的共同邻居定位。
        for (id in saved) {
            if (id in observedIds) {
                if (missing.isNotEmpty()) {
                    beforeAnchor[id] = missing
                    missing = mutableListOf()
                }
            } else {
                missing.add(id)
            }
        }
        return buildList {
            for (id in observed) {
                addAll(beforeAnchor[id].orEmpty())
                add(id)
                if (id == lastShared) addAll(missing)
            }
        }
    }

    private fun saveRetainedPost(account: String, snsId: Long, updated: RetainedPost) {
        runCatching {
            // 使用宿主的 protobuf 保存评论，保留回复关系等字段。
            val payload = SnsObject().apply {
                CommentUserList = LinkedList(updated.comments.values)
                CommentUserListCount = CommentUserList.size
                CommentCount = CommentUserList.size
            }
            val encoded = Base64.encodeToString(payload.toByteArray(), Base64.NO_WRAP)
            val json = JSONObject().put("order", JSONArray(updated.order)).put("comments", encoded)
            WePrefs.putString(retainedPostKey(account, snsId), json.toString())
        }.onFailure { WeLogger.w(TAG, "保存持久化拦截评论失败 snsId=$snsId", it) }
        retainedPosts.put(account to snsId, updated)
    }

    private val methodMergeDeletedComments by dexMethod(allowFailure = true) {
        searchPackages("com.tencent.mm.plugin.sns.model")
        matcher {
            paramTypes("com.tencent.mm.plugin.sns.storage.SnsInfo", "com.tencent.mm.protocal.protobuf.SnsObject")
            returnType("void")
            usingEqStrings("checkLocalDeletedComment")
        }
    }

    private fun installCommentMergeHook() {
        if (methodMergeDeletedComments.isPlaceholder) {
            WeLogger.w(TAG, "未定位微信评论合并入口")
            return
        }
        methodMergeDeletedComments.hookBefore {
            retainMissingOwnComment(args[0], args[1])
            logCommentMerge(args[0], args[1], "合并前")
        }
        methodMergeDeletedComments.hookAfter { logCommentMerge(args[0], args[1], "合并后") }
        WeLogger.i(TAG, "已安装评论合并补拦截")
    }

    private fun completeCommentIds(snsObject: SnsObject): List<Int>? {
        val comments = snsObject.CommentUserList.orEmpty()
        if (snsObject.CommentCount != comments.size || snsObject.CommentUserListCount != comments.size) return null
        val ids = comments.mapNotNull(::syncedCommentId)
        return ids.takeIf { it.size == comments.size && 0 !in it && it.size == it.toSet().size }
    }

    private fun retainMissingOwnComment(info: Any?, incoming: Any?) {
        val account = WeApi.selfWxId
        if (account.isBlank() || info == null || incoming !is SnsObject) return
        val owner = WeMomentsApi.getOwnerWxId(info)
        if (owner.isNullOrBlank() || owner == account || incoming.Username != owner) return
        val snsId = incoming.reflekt().firstFieldOrNull { name = "Id" }?.get() as? Long ?: return
        if (snsId == 0L || snsId == Long.MAX_VALUE) return
        val previous = WeMomentsApi.readSnsObject(info) ?: return
        if (previous.reflekt().firstFieldOrNull { name = "Id" }?.get() != snsId) return
        val order = completeCommentIds(previous) ?: return
        val receivedIds = completeCommentIds(incoming)?.toSet() ?: return
        if (!order.containsAll(receivedIds)) return

        val known = retainedPost(account, snsId).comments
        val missing = linkedMapOf<Int, Any>()
        for (comment in previous.CommentUserList) {
            val id = syncedCommentId(comment) ?: return
            if (id in receivedIds || id in known || isMarkedSyncedComment(comment)) continue
            val author = comment.reflekt().firstFieldOrNull { name = "d" }?.get() as? String
            if (author != account) return
            missing[id] = comment
        }
        if (!retainComments(account, snsId, order, missing)) return
        for (id in missing.keys) {
            val key = CommentDeleteKey(account, snsId, id)
            if (logSyncDelete(key, "complete-list", "评论合并收到完整列表，已保留缺失的本账号评论")) {
                AntiMomentsDelete.scheduleSyncReadback(account, snsId, id)
            }
        }
    }

    private fun isMarkedSyncedComment(comment: Any?): Boolean {
        val text = comment?.reflekt()?.firstFieldOrNull { name = "h" }?.get() as? String
        return text?.startsWith(INTERCEPT_MARKER) == true
    }

    private fun logCommentMerge(info: Any?, incoming: Any?, phase: String) {
        val account = WeApi.selfWxId
        if (account.isBlank() || info == null || incoming !is SnsObject) return
        val owner = WeMomentsApi.getOwnerWxId(info)
        if (owner.isNullOrBlank() || owner == account) return
        val snsId = incoming.reflekt().firstFieldOrNull { name = "Id" }?.get() as? Long ?: return
        if (snsId == 0L || snsId == Long.MAX_VALUE) return
        val received = incoming.CommentUserList.orEmpty().associateBy(::syncedCommentId)
        val previous = WeMomentsApi.readSnsObject(info)?.CommentUserList.orEmpty()
        for (comment in previous) {
            val id = syncedCommentId(comment)?.takeIf { it != 0 } ?: continue
            val reflected = comment?.reflekt() ?: continue
            val author = reflected.firstFieldOrNull { name = "d" }?.get() as? String
            if (author != account) continue
            val receivedComment = received[id]
            val oldFlag = reflected.firstFieldOrNull { name = "s" }?.get() as? Int
            val newFlag = receivedComment?.reflekt()?.firstFieldOrNull { name = "s" }?.get() as? Int
            if (receivedComment != null && oldFlag == 0 && newFlag == 0) continue
            logSyncDelete(CommentDeleteKey(account, snsId, id), "merge:$phase:$oldFlag:$newFlag",
                "评论$phase incoming=${receivedComment != null} 原删除位=$oldFlag 新删除位=$newFlag")
        }
    }

    private fun installSyncDeleteHook() {
        if (methodSyncDeleteComment.isPlaceholder) {
            WeLogger.w(TAG, "微信 8.0.80 评论删除通知入口未找到")
            return
        }
        methodSyncDeleteComment.hookBefore {
            val snsId = args.getOrNull(2) as? Long ?: return@hookBefore
            val event = args.getOrNull(1) ?: return@hookBefore
            if (retainSyncedComment(snsId, event)) result = true
        }
        WeLogger.i(TAG, "已安装评论删除通知：${methodSyncDeleteComment.method.name}")
    }

    private fun retainSyncedComment(snsId: Long, event: Any): Boolean {
        if (snsId == 0L || snsId == Long.MAX_VALUE) return false
        val selfWxId = WeApi.selfWxId
        if (selfWxId.isBlank()) return false

        // 8.0.80 的同步分发已确认：sf6.h=9，sf6.p 与评论列表项 mg6.m 匹配。
        val action = event.reflekt()
        val actionType = action.firstFieldOrNull { name = "h" }?.get() as? Int
        val actor = action.firstFieldOrNull { name = "d" }?.get() as? String
        val commentId = action.firstFieldOrNull { name = "p" }?.get() as? Int ?: 0
        val logKey = CommentDeleteKey(selfWxId, snsId, commentId)
        val actorRole = when {
            actor.isNullOrBlank() -> "missing"
            actor == selfWxId -> "self"
            else -> "other"
        }
        if (actionType != 9 || actorRole == "missing" || commentId == 0) {
            logSyncDelete(logKey, "skip:$actionType:$actorRole",
                "跳过评论删除通知 type=$actionType actor=$actorRole")
            return false
        }

        val info = WeMomentsApi.getSnsInfoBySnsId(snsId)
        val original = info?.let(WeMomentsApi::readSnsObject)?.CommentUserList.orEmpty()
        val snapshot = (if (actorRole == "self") localRequests.get(logKey) else recentComments.get(logKey))?.takeIf {
            android.os.SystemClock.elapsedRealtime() - it.capturedAt < 60_000L
        }
        val current = original.firstOrNull { syncedCommentId(it) == commentId }
        val comment = if (actorRole == "self" && snapshot == null) null else current ?: snapshot?.value
        if (comment != null) {
            val order = if (current == null && snapshot != null) snapshot.order else original.mapNotNull(::syncedCommentId)
            retainComments(selfWxId, snsId, order, mapOf(commentId to comment))
            if (actorRole == "self") localRequests.remove(logKey)
        }
        val author = comment?.reflekt()?.firstFieldOrNull { name = "d" }?.get() as? String
        val matched = comment != null
        val status = if (matched) "已阻止评论删除通知" else "本地评论列表未匹配"
        if (logSyncDelete(logKey, "match:$matched",
                "$status type=$actionType actor=$actorRole row=${info != null} " +
                    "snapshot=${current == null && snapshot != null} " +
                    "authorKnown=${!author.isNullOrBlank()} authorSelf=${author == selfWxId} " +
                    "actorIsAuthor=${!author.isNullOrBlank() && actor == author}") && matched
        ) {
            AntiMomentsDelete.scheduleSyncReadback(selfWxId, snsId, commentId)
        }
        return matched
    }

    private fun logSyncDelete(key: CommentDeleteKey, branch: String, message: String): Boolean {
        val logKey = key to branch
        val now = android.os.SystemClock.elapsedRealtime()
        synchronized(syncDeleteLoggedAt) {
            val last = syncDeleteLoggedAt.get(logKey)
            if (last != null && now - last < 60_000L) return false
            syncDeleteLoggedAt.put(logKey, now)
        }
        WeLogger.i(TAG, "$message snsId=${key.snsId} commentId=${key.commentId}")
        return true
    }

    internal fun hasSyncedComment(info: Any, commentId: Int): Boolean? {
        val snsObject = WeMomentsApi.readSnsObject(info) ?: return null
        return snsObject.CommentUserList.orEmpty().any { syncedCommentId(it) == commentId }
    }

    private fun syncedCommentId(comment: Any?): Int? =
        comment?.reflekt()?.firstFieldOrNull { name = "m" }?.get() as? Int

    override fun onUpdate(
        table: String,
        values: ContentValues,
        whereClause: String?,
        whereArgs: Array<String>?,
        conflictAlgorithm: Int,
    ) {
        if (table != "SnsInfo") return
        val raw = values.getAsByteArray("attrBuf") ?: return
        val account = WeApi.selfWxId
        if (account.isBlank()) return
        runCatching {
            val snsId = values.getAsLong("snsId") ?: AntiMomentsDelete.singleSnsId(whereClause, whereArgs)
            val snsObject = WeMomentsApi.parseSnsAttrBuf(raw)
            val targetId = snsId ?: (snsObject.reflekt().firstFieldOrNull { name = "Id" }?.get() as? Long)
                ?: return@runCatching
            if (targetId == 0L || targetId == Long.MAX_VALUE) return@runCatching
            val comments = LinkedList(snsObject.CommentUserList.orEmpty())
            val ids = comments.map(::syncedCommentId).toMutableList()
            rememberOwnCommentChanges(account, targetId, comments.associateBy(::syncedCommentId))
            val now = android.os.SystemClock.elapsedRealtime()
            for ((key, request) in localRequests.snapshot()) {
                if (key.account != account || key.snsId != targetId || key.commentId in ids ||
                    now - request.capturedAt >= 60_000L
                ) continue
                retainComments(account, targetId, request.order, mapOf(key.commentId to request.value))
                // 留到同步通知确认或自然过期，供本机删除回执按同一 ID 匹配。
                logSyncDelete(key, "local-writeback", "已匹配本机删除评论写回")
            }
            val retained = synchronized(retainedPosts) {
                val saved = retainedPost(account, targetId)
                if (saved.comments.isEmpty()) return@synchronized saved
                // 宿主写回中未被本地标记的评论可校正旧顺序。跳过已补回的条目，避免把旧错位当成依据。
                val observed = comments.filterNot(::isMarkedSyncedComment).mapNotNull(::syncedCommentId)
                if (observed.none(saved.comments::containsKey)) return@synchronized saved
                val order = mergeCommentOrder(saved.order, observed)
                if (order == saved.order) return@synchronized saved
                saved.copy(order = order).also { saveRetainedPost(account, targetId, it) }
            }
            val (order, retainedComments) = retained
            if (retainedComments.isEmpty()) return@runCatching

            val before = ids.toList()
            val restored = mutableListOf<Int>()
            var marked = false
            for ((id, cachedComment) in retainedComments.entries.sortedBy {
                order.indexOf(it.key).takeIf { index -> index >= 0 } ?: Int.MAX_VALUE
            }) {
                val existing = ids.indexOf(id)
                if (existing >= 0) {
                    if (hasNativeDeleteFlag(comments[existing])) {
                        synchronized(cachedComment) { markSyncedComment(cachedComment) }
                        comments[existing] = cachedComment
                        marked = true
                    } else if (markSyncedComment(comments[existing])) {
                        marked = true
                    }
                    continue
                }
                val rank = order.indexOf(id)
                val next = if (rank < 0) null else order.drop(rank + 1).firstNotNullOfOrNull { id ->
                    ids.indexOf(id).takeIf { it >= 0 }
                }
                val previous = if (rank <= 0) null else order.take(rank).asReversed().firstNotNullOfOrNull { id ->
                    ids.indexOf(id).takeIf { it >= 0 }
                }
                val insertion = next ?: previous?.plus(1) ?: rank.takeIf { it >= 0 }?.coerceAtMost(ids.size)
                    ?: ids.size
                synchronized(cachedComment) { markSyncedComment(cachedComment) }
                comments.add(insertion, cachedComment)
                ids.add(insertion, id)
                restored.add(id)
            }
            if (restored.isEmpty() && !marked) return@runCatching
            snsObject.CommentUserList = comments
            snsObject.CommentUserListCount = comments.size
            snsObject.CommentCount += restored.size
            values.put("attrBuf", snsObject.toByteArray())
            if (restored.isNotEmpty()) {
                WeLogger.i(TAG, "评论顺序写回 snsId=$targetId before=$before after=$ids restored=$restored")
            }
        }.onFailure { WeLogger.w(TAG, "同步写回补回评论失败", it) }
    }

    private fun rememberOwnCommentChanges(account: String, snsId: Long, incoming: Map<Int?, Any?>) {
        val info = WeMomentsApi.getSnsInfoBySnsId(snsId) ?: return
        val previous = WeMomentsApi.readSnsObject(info)?.CommentUserList.orEmpty()
        val order = previous.mapNotNull(::syncedCommentId)
        // 兼容旧版只写进 attrBuf 的拦截评论，趁刷新覆盖之前迁移。
        val marked = previous.mapNotNull { comment ->
            val id = syncedCommentId(comment)?.takeIf { it != 0 } ?: return@mapNotNull null
            val text = comment.reflekt().firstFieldOrNull { name = "h" }?.get() as? String
            if (text?.startsWith("$INTERCEPT_MARKER ") == true) id to comment else null
        }.toMap()
        if (retainComments(account, snsId, order, marked)) {
            WeLogger.i(TAG, "已迁移本地已标记的拦截评论 snsId=$snsId")
        }
        val owner = WeMomentsApi.getOwnerWxId(info)
        if (owner.isNullOrBlank() || owner == account) return
        val retained = retainedPost(account, snsId).comments
        for (comment in previous) {
            val id = syncedCommentId(comment) ?: continue
            if (id == 0) continue
            val newComment = incoming[id]
            val nativeDeleted = hasNativeDeleteFlag(comment) || hasNativeDeleteFlag(newComment)
            if (newComment != null && !nativeDeleted) continue
            val author = comment.reflekt().firstFieldOrNull { name = "d" }?.get() as? String
            if (author != account) continue
            val key = CommentDeleteKey(account, snsId, id)
            if (id in retained) continue
            if (nativeDeleted) {
                // 微信会在被动态作者删除的本账号评论上写入 mg6.s，独立于删除通知。
                retainComments(account, snsId, order, mapOf(id to comment))
                logSyncDelete(key, "native-delete-flag", "由宿主删除位确认本账号评论被删除")
            } else {
                // 列表缺项也可能来自部分刷新，保留旧值等删除通知确认。
                recentComments.put(key, RecentComment(comment, order, android.os.SystemClock.elapsedRealtime()))
                logSyncDelete(key, "missing-before-sync", "写回缺少本账号评论，已暂存原条目")
            }
        }
    }

    private fun hasNativeDeleteFlag(comment: Any?): Boolean =
        (comment?.reflekt()?.firstFieldOrNull { name = "s" }?.get() as? Int) == 1

    private fun markSyncedComment(comment: Any?): Boolean {
        val field = comment?.reflekt()?.firstFieldOrNull { name = "h" } ?: return false
        val text = field.get() as? String ?: return false
        var changed = false
        val nativeFlag = comment.reflekt().firstFieldOrNull { name = "s" }
        if (nativeFlag?.get() == 1) {
            nativeFlag.set(0)
            changed = true
        }
        if (text.isBlank() || text.startsWith(INTERCEPT_MARKER)) return changed
        field.set("$INTERCEPT_MARKER $text")
        return true
    }

    internal fun snsExecSqlMethod(): java.lang.reflect.Method? =
        if (methodSnsSqliteDbExecSql1.isPlaceholder) null else methodSnsSqliteDbExecSql1.method

    override fun onDisable() {
        WeDatabaseListenerApi.removeListener(this)
        synchronized(retainedPosts) { retainedPosts.evictAll() }
        recentComments.evictAll()
        localRequests.evictAll()
        synchronized(syncDeleteLoggedAt) { syncDeleteLoggedAt.evictAll() }
    }

    // ── dex matchers ────────────────────────────────────────────────────────────

    // Safety-net: low-level SQL executor inside SnsSqliteDB / SnsCommentStorage
    private val methodSnsSqliteDbExecSql1 by dexMethod(allowFailure = true) {
        matcher {
            usingEqStrings("com.tencent.mm.plugin.sns.storage.SnsSqliteDB", "execSQL")
            paramCount = 2
        }
    }
    private val methodSnsSqliteDbExecSql2 by dexMethod(allowFailure = true) {
        matcher {
            usingEqStrings("com.tencent.mm.plugin.sns.storage.SnsSqliteDB", "execSQL")
            paramCount = 3
        }
    }

    // SnsCommentStorage.deleteComment(snsId, commentSvrId, type)
    private val methodSnsCommentStorageDeleteComment by dexMethod(allowFailure = true) {
        matcher {
            usingEqStrings("deleteComment", "com.tencent.mm.plugin.sns.storage.SnsCommentStorage")
        }
    }

    // SnsCommentStorage.deleteBySnsId(snsId)
    private val methodSnsCommentStorageDeleteCommentBySnsId by dexMethod(allowFailure = true) {
        matcher {
            usingEqStrings("deleteBySnsId", "com.tencent.mm.plugin.sns.storage.SnsCommentStorage")
        }
    }

    // SnsComment.setCommentDelFlag() — prevents WeChat's in-memory soft-delete flag
    private val methodSnsCommentSetCommentDelFlag by dexMethod(allowFailure = true) {
        matcher {
            usingEqStrings("setCommentDelFlag", "com.tencent.mm.plugin.sns.storage.SnsComment")
        }
    }

    // SnsComment.convertFrom(Cursor) — called when WeChat reads a comment row from DB
    private val methodSnsCommentConvertFromCursor by dexMethod(allowFailure = true) {
        matcher {
            usingEqStrings("convertFrom", "com.tencent.mm.plugin.sns.storage.SnsComment")
        }
    }

    // ── DB helpers ───────────────────────────────────────────────────────────────

    /**
     * Retrieves the l75.k0 DB handle from a SnsCommentStorage instance.
     * w1 (SnsCommentStorage) holds it as the sole non-builtin final instance field.
     */
    private fun getSnsSqliteDb(param: XC_MethodHook.MethodHookParam): Any {
        return param.thisObject.reflekt().firstField {
            type { !it.isBuiltin }
            modifiers(Modifiers.FINAL)
        }.get()!!
    }

    /**
     * update(table, ContentValues, whereClause, whereArgs) — present in all known versions.
     * 8.0.72: y55.i0.e  |  8.0.74+: l75.k0.p
     * Using ContentValues avoids the execSQL(table, sql, Object[]) overload that is absent
     * in older builds, and handles BLOB columns (curActionBuf) natively.
     */
    private fun updateRow(
        param: XC_MethodHook.MethodHookParam,
        table: String,
        values: ContentValues,
        whereClause: String,
        whereArgs: Array<String>,
    ): Int {
        return getSnsSqliteDb(param).reflekt().firstMethod {
            parameters(BString, ContentValues::class, BString, StrArr)
            returnType = int
        }.invoke(table, values, whereClause, whereArgs) as Int
    }

    /** k0.B / y55.i0.j — raw query returning a Cursor */
    private fun rawQuery(
        param: XC_MethodHook.MethodHookParam,
        sql: String,
        args: Array<String>,
    ): Cursor {
        return getSnsSqliteDb(param).reflekt().firstMethod {
            parameters(BString, StrArr)
            returnType = Cursor::class
        }.invoke(sql, args) as Cursor
    }

    // ── hooks ────────────────────────────────────────────────────────────────────

    private fun installLocalCommentCapture() {
        val constructor = runCatching { ctorCommentOperation.constructor }.getOrNull() ?: return
        constructor.hookBefore {
            val operation = args.getOrNull(1) as? Int ?: return@hookBefore
            if (operation != 4 && operation != 6) return@hookBefore
            val snsId = args.getOrNull(0) as? Long ?: return@hookBefore
            val account = WeApi.selfWxId
            if (snsId == 0L || snsId == Long.MAX_VALUE || account.isBlank()) return@hookBefore
            val requestComment = args.getOrNull(2) ?: return@hookBefore
            val id = syncedCommentId(requestComment)?.takeIf { it != 0 } ?: return@hookBefore
            val info = WeMomentsApi.getSnsInfoBySnsId(snsId) ?: return@hookBefore
            val original = WeMomentsApi.readSnsObject(info)?.CommentUserList.orEmpty()
            val comment = original.firstOrNull { syncedCommentId(it) == id } ?: return@hookBefore
            val author = comment.reflekt().firstFieldOrNull { name = "d" }?.get() as? String
            if (author != account && WeMomentsApi.getOwnerWxId(info) != account) return@hookBefore
            val key = CommentDeleteKey(account, snsId, id)
            localRequests.put(key, RecentComment(comment, original.mapNotNull(::syncedCommentId),
                android.os.SystemClock.elapsedRealtime()))
            logSyncDelete(key, "local-request", "已捕获本机删除评论请求")
        }
    }

    override fun onEnable() {
        if (HostInfo.versionCode == AntiMomentsDelete.WECHAT_8080_BUILD) {
            installSyncDeleteHook()
            installCommentMergeHook()
            installLocalCommentCapture()
            WeDatabaseListenerApi.addListener(this, modifiesUpdateValues = true)
            return
        }
        // 锚点状态一次性打印：哪个失效一目了然（锚点全失效时功能自然无效，不需要再猜）
        WeLogger.i(
            TAG,
            "anchors: execSql=" + !methodSnsSqliteDbExecSql1.isPlaceholder +
                " deleteComment=" + !methodSnsCommentStorageDeleteComment.isPlaceholder +
                " deleteBySnsId=" + !methodSnsCommentStorageDeleteCommentBySnsId.isPlaceholder +
                " setCommentDelFlag=" + !methodSnsCommentSetCommentDelFlag.isPlaceholder +
                " convertFrom=" + !methodSnsCommentConvertFromCursor.isPlaceholder
        )
        // Safety net: block any raw DELETE SQL that bypasses the storage methods.
        listOf(
            methodSnsSqliteDbExecSql1,
            methodSnsSqliteDbExecSql2
        ).forEach {
            if (it.isPlaceholder) return@forEach
            it.hookBefore {
                val table = args.getOrNull(0) as? String ?: return@hookBefore
                val sql = args.getOrNull(1) as? String ?: return@hookBefore
                if (table == SNS_COMMENT && sql.lowercase().contains("delete from")) {
                    try {
                        // 仅当原方法返回 boolean 时才设置 result = false，避免对非 boolean 方法（如 getInstance）造成 ClassCastException
                        if (method is java.lang.reflect.Method) {
                            val returnType = (method as java.lang.reflect.Method).returnType
                            if (returnType == Boolean::class.javaPrimitiveType || returnType == java.lang.Boolean::class.java) {
                                result = false
                            }
                        }
                    } catch (e: Throwable) {
                        // 兜底异常捕获，防止单条 Hook 异常导致微信主线程崩溃
                    }
                }
            }
        }

        // Block WeChat's own in-memory soft-delete bit so the object stays "live".
        if (!methodSnsCommentSetCommentDelFlag.isPlaceholder) methodSnsCommentSetCommentDelFlag.hookBefore {
            try {
                // 仅当原方法返回 void 时才设置 result = null，避免对非 void 方法（如 getInstance）造成 ClassCastException
                if (method is java.lang.reflect.Method) {
                    val returnType = (method as java.lang.reflect.Method).returnType
                    if (returnType == Void.TYPE) {
                        result = null
                    }
                }
            } catch (e: Throwable) {
                // 兜底异常捕获，防止单条 Hook 异常导致微信主线程崩溃
            }
        }

        // Rescue comments that were soft-deleted before the module was active.
        // These rows are still in the DB but carry WeChat's delete bit (bit 0) in commentflag.
        // hookAfter ensures all fields are populated from the cursor before we inspect them.
        if (!methodSnsCommentConvertFromCursor.isPlaceholder) methodSnsCommentConvertFromCursor.hookAfter {
            val flagField = thisObject.reflekt().firstField {
                name = "field_commentflag"
                superclass()
            }
            val flag = flagField.get() as? Int ?: return@hookAfter

            // Bit 0 = WeChat's own delete marker; bit 8 = our INTERCEPTED_FLAG.
            // Only act on rows WeChat deleted but we haven't yet processed.
            if (flag and 1 == 0) return@hookAfter

            // Clear WeChat's delete bit so the comment is treated as live,
            // and stamp our intercepted bit so markAndBlockDelete skips it on future deletes.
            flagField.set(flag and 1.inv() or INTERCEPTED_FLAG)

            // Inject the visual marker into the comment text in memory.
            val bufField = thisObject.reflekt().firstField {
                name = "field_curActionBuf"
                superclass()
            }
            val buf = bufField.get() as? ByteArray ?: return@hookAfter
            bufField.set(injectMarkerIntoBuf(buf))
        }

        // deleteComment(snsId: Long, commentSvrId: Long, type: Int) — single comment
        if (!methodSnsCommentStorageDeleteComment.isPlaceholder) methodSnsCommentStorageDeleteComment.hookBefore {
            val snsId = args[0] as Long
            val commentSvrId = args[1] as Long
            markAndBlockDelete(
                param = this,
                whereClause = "snsID = ? AND commentSvrID = ?",
                whereArgs = arrayOf(snsId.toString(), commentSvrId.toString()),
            )
        }

        // deleteBySnsId(snsId: Long) — all comments on a moment
        if (!methodSnsCommentStorageDeleteCommentBySnsId.isPlaceholder) methodSnsCommentStorageDeleteCommentBySnsId.hookBefore {
            val snsId = args[0] as Long
            markAndBlockDelete(
                param = this,
                whereClause = "snsID = ?",
                whereArgs = arrayOf(snsId.toString()),
            )
        }
    }

    // ── core logic ───────────────────────────────────────────────────────────────

    /**
     * Iterates over every comment matching [whereClause], injects [INTERCEPT_MARKER] into
     * the text field of the curActionBuf protobuf, sets [INTERCEPTED_FLAG] in commentflag,
     * persists both back to DB, then cancels the deletion by setting result = true.
     *
     * Uses rowid for per-row updates so that each comment's curActionBuf is updated
     * independently (important for deleteBySnsId which may match many rows).
     */
    private fun markAndBlockDelete(
        param: XC_MethodHook.MethodHookParam,
        whereClause: String,
        whereArgs: Array<String>,
    ) {
        WeLogger.i(TAG, "收到评论删除请求: $whereClause / ${whereArgs.toList()}")
        try {
            val cursor = rawQuery(
                param,
                "SELECT rowid, curActionBuf, commentflag FROM $SNS_COMMENT WHERE $whereClause",
                whereArgs,
            )
            cursor.use { cursor ->
                while (cursor.moveToNext()) {
                    val rowId = cursor.getLong(0)
                    val actionBuf = cursor.getBlob(1)     // nullable — some rows may have no buf
                    val currentFlag = cursor.getInt(2)

                    // Skip if already marked (idempotent).
                    if (currentFlag and INTERCEPTED_FLAG != 0) continue

                    val newFlag = currentFlag or INTERCEPTED_FLAG
                    val newBuf = injectMarkerIntoBuf(actionBuf)

                    val cv = ContentValues().apply {
                        put("curActionBuf", newBuf)
                        put("commentflag", newFlag)
                    }
                    updateRow(param, SNS_COMMENT, cv, "rowid = ?", arrayOf(rowId.toString()))
                }
            }
        } catch (e: Exception) {
            WeLogger.e(TAG, "markAndBlockDelete failed", e)
        }
        // Cancel the deletion regardless of whether the marker injection succeeded.
        try {
            // 仅当原方法返回 boolean 时才设置 result = true，避免对非 boolean 方法（如 getInstance）造成 ClassCastException
            if (param.method is java.lang.reflect.Method) {
                val returnType = (param.method as java.lang.reflect.Method).returnType
                if (returnType == Boolean::class.javaPrimitiveType || returnType == java.lang.Boolean::class.java) {
                    param.result = true
                }
            }
        } catch (e: Throwable) {
            // 兜底异常捕获，防止单条 Hook 异常导致微信主线程崩溃
        }
    }

    /**
     * Decodes [buf] as [SnsCommentActionProto], prepends [INTERCEPT_MARKER] to
     * [SnsCommentActionProto.content] (field 1), and re-encodes.
     *
     * For sticker/emoji comments field 1 is null or absent — those return [buf] unchanged.
     * WeChat renders stickers from the opaque sub-messages at fields 14/16, so a missing
     * or modified field 1 has no effect on sticker display. The [INTERCEPTED_FLAG] bit in
     * `commentflag` still marks the row in the DB.
     *
     * Returns [buf] unchanged on any parse or encode failure.
     */
    private fun injectMarkerIntoBuf(buf: ByteArray?): ByteArray {
        if (buf == null || buf.isEmpty()) return buf ?: ByteArray(0)
        return try {
            val proto = SnsCommentActionProto.decode(buf)
            val content = proto.content
                ?: return buf  // field 1 absent — sticker/emoji comment, nothing to mark
            if (content.contains(INTERCEPT_MARKER)) return buf
            proto.copy(content = "$INTERCEPT_MARKER $content")
                .encode()
                .takeIf { it.isNotEmpty() } ?: buf
        } catch (e: Exception) {
            WeLogger.e(TAG, "injectMarkerIntoBuf failed", e)
            buf
        }
    }
}
