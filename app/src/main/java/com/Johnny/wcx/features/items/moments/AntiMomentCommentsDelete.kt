package com.Johnny.wcx.features.items.moments

import android.content.ContentValues
import android.database.Cursor
import android.util.LruCache
import de.robv.android.xposed.XC_MethodHook
import dev.ujhhgtg.reflekt.reflekt
import dev.ujhhgtg.reflekt.utils.Modifiers
import dev.ujhhgtg.reflekt.utils.isBuiltin
import com.Johnny.wcx.dexkit.abc.IResolveDex
import com.Johnny.wcx.dexkit.dsl.dexMethod
import com.Johnny.wcx.features.api.core.WeApi
import com.Johnny.wcx.features.api.core.WeDatabaseListenerApi
import com.Johnny.wcx.features.api.net.models.protobuf.SnsCommentActionProto
import com.Johnny.wcx.features.api.ui.WeMomentsApi
import com.Johnny.wcx.features.core.Feature
import com.Johnny.wcx.features.core.SwitchFeature
import com.Johnny.wcx.features.items.moments.AntiMomentCommentsDelete.INTERCEPTED_FLAG
import com.Johnny.wcx.features.items.moments.AntiMomentCommentsDelete.INTERCEPT_MARKER
import com.Johnny.wcx.utils.HostInfo
import com.Johnny.wcx.utils.WeLogger
import com.Johnny.wcx.utils.reflection.BString
import com.Johnny.wcx.utils.reflection.StrArr
import com.Johnny.wcx.utils.reflection.int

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

    private data class CommentDeleteKey(val account: String, val snsId: Long, val commentId: Int)
    private val retainedComments = LruCache<CommentDeleteKey, Any>(128)
    private val originalOrders = LruCache<Pair<String, Long>, List<Int>>(128)
    private val syncDeleteLoggedAt = LruCache<Pair<CommentDeleteKey, String>, Long>(128)

    // 8.0.80 上部分删除不走 processCommentDelAction（例如随整条 attrBuf 下发），
    // 只靠删除通知缓存会漏。这里按 snsId 保存上一份评论列表，onUpdate 时比对补回缺失项。
    private val commentSnapshots = LruCache<Pair<String, Long>, List<Any>>(64)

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
        if (actionType != 9 || actorRole != "other" || commentId == 0) {
            logSyncDelete(logKey, "skip:$actionType:$actorRole",
                "跳过评论删除通知 type=$actionType actor=$actorRole")
            return false
        }

        val info = WeMomentsApi.getSnsInfoBySnsId(snsId)
        val original = info?.let(WeMomentsApi::readSnsObject)?.CommentUserList.orEmpty()
        val comment = original.firstOrNull { syncedCommentId(it) == commentId }
        if (comment != null) synchronized(retainedComments) {
            val orderKey = selfWxId to snsId
            originalOrders.put(orderKey, (originalOrders.get(orderKey).orEmpty() +
                original.mapNotNull(::syncedCommentId)).distinct())
            retainedComments.put(logKey, comment)
        }
        val author = comment?.reflekt()?.firstFieldOrNull { name = "d" }?.get() as? String
        val matched = comment != null
        val status = if (matched) "已阻止评论删除通知" else "本地评论列表未匹配"
        if (logSyncDelete(logKey, "match:$matched",
                "$status type=$actionType actor=$actorRole row=${info != null} " +
                    "authorKnown=${!author.isNullOrBlank()} authorSelf=${author == selfWxId} " +
                    "actorIsAuthor=${!author.isNullOrBlank() && actor == author}") && matched
        ) {
            AntiMomentsDelete.scheduleSyncReadback(selfWxId, snsId, commentId)
        }
        return matched
    }

    // 保存当前 snsId 下的评论列表，作为下一次 attrBuf 更新的比对基准。
    private fun snapshotComments(account: String, snsId: Long) {
        if (snsId == 0L || snsId == Long.MAX_VALUE) return
        val info = WeMomentsApi.getSnsInfoBySnsId(snsId) ?: return
        val comments = WeMomentsApi.readSnsObject(info)?.CommentUserList.orEmpty()
        if (comments.isEmpty()) return
        synchronized(commentSnapshots) { commentSnapshots.put(account to snsId, comments.toList()) }
    }

    // 存储层删除是各条删除路径的共同出口。不管删除通知走哪条分支，
    // 真正删库前都留一份快照，后续 attrBuf 更新时据此补回。
    private fun installStorageCapture() {
        if (!methodSnsCommentStorageDeleteComment.isPlaceholder) {
            methodSnsCommentStorageDeleteComment.hookBefore {
                val snsId = args.getOrNull(0) as? Long ?: return@hookBefore
                val account = WeApi.selfWxId
                if (account.isNotBlank()) snapshotComments(account, snsId)
            }
        }
        // 整条动态删除时评论一并清空，不属于单条评论撤回，快照直接作废。
        if (!methodSnsCommentStorageDeleteCommentBySnsId.isPlaceholder) {
            methodSnsCommentStorageDeleteCommentBySnsId.hookBefore {
                val snsId = args.getOrNull(0) as? Long ?: return@hookBefore
                val account = WeApi.selfWxId
                if (account.isNotBlank()) synchronized(commentSnapshots) { commentSnapshots.remove(account to snsId) }
            }
        }
        WeLogger.i(
            TAG,
            "存储层评论删除捕获: deleteComment=" + !methodSnsCommentStorageDeleteComment.isPlaceholder +
                " deleteBySnsId=" + !methodSnsCommentStorageDeleteCommentBySnsId.isPlaceholder
        )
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
        if (retainedComments.size() == 0 && commentSnapshots.size() == 0) return
        val raw = values.getAsByteArray("attrBuf") ?: return
        val account = WeApi.selfWxId
        if (account.isBlank()) return
        runCatching {
            val snsId = values.getAsLong("snsId") ?: AntiMomentsDelete.singleSnsId(whereClause, whereArgs)
            if (snsId != null) {
                val hasOrder = originalOrders.get(account to snsId) != null
                val hasSnapshot = synchronized(commentSnapshots) { commentSnapshots.get(account to snsId) } != null
                if (!hasOrder && !hasSnapshot) return@runCatching
            }
            val snsObject = WeMomentsApi.parseSnsAttrBuf(raw)
            val targetId = snsId ?: (snsObject.reflekt().firstFieldOrNull { name = "Id" }?.get() as? Long)
                ?: return@runCatching
            val (order, retained) = synchronized(retainedComments) {
                originalOrders.get(account to targetId).orEmpty() to retainedComments.snapshot()
                    .filterKeys { it.account == account && it.snsId == targetId }
            }
            // 删除通知缓存 + 存储层快照一起作为补回来源：前者覆盖拿到删除通知的情况，
            // 后者覆盖删除通知走了别的路径、只下发整条 attrBuf 的情况。
            val snapshot = synchronized(commentSnapshots) { commentSnapshots.get(account to targetId) }.orEmpty()
            if (retained.isEmpty() && snapshot.isEmpty()) return@runCatching

            val comments = java.util.LinkedList(snsObject.CommentUserList.orEmpty())
            val ids = comments.map(::syncedCommentId).toMutableList()
            val before = ids.toList()

            // 顺序基准：通知记录的原始顺序在前，快照顺序补充在后
            val snapshotOrder = snapshot.mapNotNull(::syncedCommentId)
            val sequence = (order + snapshotOrder).distinct()
            val candidates = LinkedHashMap<Int, Any>()
            for ((key, cached) in retained) candidates[key.commentId] = cached
            for (comment in snapshot) {
                val id = syncedCommentId(comment) ?: continue
                if (id !in candidates) candidates[id] = comment
            }

            val restored = mutableListOf<Int>()
            var marked = false
            for ((commentId, cachedComment) in candidates.entries.sortedBy {
                sequence.indexOf(it.key).takeIf { index -> index >= 0 } ?: Int.MAX_VALUE
            }) {
                val existing = ids.indexOf(commentId)
                if (existing >= 0) {
                    if (markSyncedComment(comments[existing])) marked = true
                    continue
                }
                val rank = sequence.indexOf(commentId)
                val next = if (rank < 0) null else sequence.drop(rank + 1).firstNotNullOfOrNull { id ->
                    ids.indexOf(id).takeIf { it >= 0 }
                }
                val previous = if (rank <= 0) null else sequence.take(rank).asReversed().firstNotNullOfOrNull { id ->
                    ids.indexOf(id).takeIf { it >= 0 }
                }
                val insertion = next ?: previous?.plus(1) ?: rank.takeIf { it >= 0 }?.coerceAtMost(ids.size)
                    ?: ids.size
                synchronized(cachedComment) { markSyncedComment(cachedComment) }
                comments.add(insertion, cachedComment)
                ids.add(insertion, commentId)
                restored.add(commentId)
            }
            // 快照跟随最新一次完整列表，避免已补回的评论下次被重复计入
            synchronized(commentSnapshots) { commentSnapshots.put(account to targetId, comments.toList()) }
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

    private fun markSyncedComment(comment: Any?): Boolean {
        val field = comment?.reflekt()?.firstFieldOrNull { name = "h" } ?: return false
        val text = field.get() as? String ?: return false
        if (text.isBlank() || text.startsWith(INTERCEPT_MARKER)) return false
        field.set("$INTERCEPT_MARKER $text")
        return true
    }

    internal fun snsExecSqlMethod(): java.lang.reflect.Method? =
        if (methodSnsSqliteDbExecSql1.isPlaceholder) null else methodSnsSqliteDbExecSql1.method

    override fun onDisable() {
        WeDatabaseListenerApi.removeListener(this)
        synchronized(retainedComments) {
            retainedComments.evictAll()
            originalOrders.evictAll()
        }
        synchronized(syncDeleteLoggedAt) { syncDeleteLoggedAt.evictAll() }
        synchronized(commentSnapshots) { commentSnapshots.evictAll() }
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

    override fun onEnable() {
        if (HostInfo.versionCode == AntiMomentsDelete.WECHAT_8080_BUILD) {
            installSyncDeleteHook()
            // 删除通知偶发不下发（作者删他人评论时），补一层存储层快照做兜底比对
            installStorageCapture()
            if (!methodSyncDeleteComment.isPlaceholder) {
                WeDatabaseListenerApi.addListener(this, modifiesUpdateValues = true)
            }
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
