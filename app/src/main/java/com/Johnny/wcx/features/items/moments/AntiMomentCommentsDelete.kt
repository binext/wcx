package com.Johnny.wcx.features.items.moments

import android.content.ContentValues
import android.content.res.Configuration
import android.database.Cursor
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.widget.TextView
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import dev.ujhhgtg.reflekt.reflekt
import dev.ujhhgtg.reflekt.utils.Modifiers
import dev.ujhhgtg.reflekt.utils.isBuiltin
import com.Johnny.wcx.dexkit.abc.IResolveDex
import com.Johnny.wcx.dexkit.dsl.dexMethod
import com.Johnny.wcx.features.api.core.WeDatabaseApi
import com.Johnny.wcx.features.api.net.models.protobuf.SnsCommentActionProto
import com.Johnny.wcx.features.api.ui.WeMomentsApi
import com.Johnny.wcx.features.core.Feature
import com.Johnny.wcx.features.core.SwitchFeature
import com.Johnny.wcx.features.items.moments.AntiMomentCommentsDelete.INTERCEPTED_FLAG
import com.Johnny.wcx.features.items.moments.AntiMomentCommentsDelete.INTERCEPT_MARKER
import com.Johnny.wcx.utils.WeLogger
import com.Johnny.wcx.utils.reflection.BString
import com.Johnny.wcx.utils.reflection.ClassLoaders
import com.Johnny.wcx.utils.reflection.StrArr
import com.Johnny.wcx.utils.reflection.int
import h.Hchat.utils.KavaReflector

@Feature(name = "朋友圈评论防撤回", categories = ["朋友圈"], description = "拦截朋友圈评论删除并添加标记")
object AntiMomentCommentsDelete : SwitchFeature(), IResolveDex {

    private const val TAG = "AntiMomentCommentsDelete"

    // Bit 8 (value 256) — unused by WeChat; persists the "intercepted" state in the DB.
    private const val INTERCEPTED_FLAG = 256

    private const val SNS_COMMENT = "SnsComment"

    /** 功能是否已装载：写入路径的恢复逻辑只在启用时介入。 */
    @Volatile
    private var active = false

    // Share the same marker string as the moments-level feature.
    private val INTERCEPT_MARKER get() = AntiMomentsDelete.INTERCEPT_MARKER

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

    // 同步响应里的「评论删除」处理器：整段跳过即评论不删
    private val methodProcessCommentDelAction by dexMethod(allowFailure = true) {
        matcher {
            usingEqStrings("processCommentDelAction", "com.tencent.mm.plugin.sns.model.NetSceneSnsSync")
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
        active = true
        installCommentBadgeHook()
        // 锚点状态一次性打印：哪个失效一目了然（锚点全失效时功能自然无效，不需要再猜）
        WeLogger.i(
            TAG,
            "anchors: execSql=" + !methodSnsSqliteDbExecSql1.isPlaceholder +
                " deleteComment=" + !methodSnsCommentStorageDeleteComment.isPlaceholder +
                " deleteBySnsId=" + !methodSnsCommentStorageDeleteCommentBySnsId.isPlaceholder +
                " setCommentDelFlag=" + !methodSnsCommentSetCommentDelFlag.isPlaceholder +
                " convertFrom=" + !methodSnsCommentConvertFromCursor.isPlaceholder +
                " commentDelAction=" + !methodProcessCommentDelAction.isPlaceholder
        )

        // 通知层：微信处理「朋友删评论」的同步指令时，整段跳过，评论不会进入删除流程。
        if (!methodProcessCommentDelAction.isPlaceholder) methodProcessCommentDelAction.hookBefore {
            val snsId = AntiMomentsDelete.pickDeletedSnsId(args) ?: return@hookBefore
            val info = WeMomentsApi.getSnsInfoBySnsId(snsId) ?: return@hookBefore
            val author = AntiMomentsDelete.foreignAuthorOrNull(info, snsId) ?: return@hookBefore
            result = true
            AntiMomentsDelete.markIntercepted(snsId)
            WeLogger.i(TAG, "sync-cmt blocked sns=$snsId author=$author")
        }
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
        WeLogger.i(TAG, "intercepted delete: $whereClause / ${whereArgs.toList()}")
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

    override fun onDisable() {
        active = false
    }

    // ── 评论区胶囊 ──────────────────────────────────────────────────────────────

    /**
     * 微信把一条动态的评论渲染进 `ImproveCommentView` 时调用：
     * `(SnsInfo, 指令对象, int, String, String, boolean)`。
     * 用「首参是 SnsInfo、末参是 boolean」这个形状定位，不用混淆后的方法名。
     *
     * 命中被拦过的动态，就在评论区文本末尾追加一个自绘胶囊；不新增控件。
     */
    private fun installCommentBadgeHook() {
        val viewClass = runCatching { ClassLoaders.HYBRID.loadClass(COMMENT_VIEW_CLASS) }.getOrNull()
        val snsInfoClass = runCatching { ClassLoaders.HYBRID.loadClass(SNS_INFO_CLASS) }.getOrNull()
        if (viewClass == null || snsInfoClass == null) {
            WeLogger.w(TAG, "评论区锚点未找到，胶囊不可用")
            return
        }
        val target = viewClass.declaredMethods.firstOrNull { method ->
            val types = method.parameterTypes
            types.size == 6 &&
                types[0] == snsInfoClass &&
                types[2] == Integer.TYPE &&
                types[3] == String::class.java &&
                types[4] == String::class.java &&
                types[5] == java.lang.Boolean.TYPE
        }
        if (target == null) {
            WeLogger.w(TAG, "评论区渲染方法未匹配，胶囊不可用")
            return
        }
        XposedBridge.hookMethod(target, object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                runCatching {
                    val info = param.args.getOrNull(0) ?: return@runCatching
                    val snsId = (KavaReflector.readField(info, "field_snsId") as? Number)?.toLong()
                        ?: return@runCatching
                    val hit = AntiMomentsDelete.isIntercepted(snsId)
                    if (badgeProbes.add(snsId)) WeLogger.i(TAG, "badge probe sns=$snsId hit=$hit")
                    if (!hit) return@runCatching
                    val tv = KavaReflector.invokeMethod(param.thisObject, "getContentTv") as? TextView
                        ?: run {
                            WeLogger.w(TAG, "badge: getContentTv 为空 sns=$snsId")
                            return@runCatching
                        }
                    appendBadge(tv)
                }.onFailure { WeLogger.e(TAG, "badge inject failed", it) }
            }
        })
        WeLogger.i(TAG, "评论区胶囊已安装: ${target.declaringClass.simpleName}#${target.name}")
    }

    private val badgeProbes = java.util.concurrent.ConcurrentHashMap.newKeySet<Long>()

    private fun appendBadge(tv: TextView) {
        val current = tv.text ?: return
        val spans = (current as? Spanned)?.getSpans(0, current.length, MomentBadgeSpan::class.java)
        if (!spans.isNullOrEmpty()) return
        val dark = (tv.context.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val builder = SpannableStringBuilder(current).append(' ')
        val end = builder.length
        builder.setSpan(
            MomentBadgeSpan(BADGE_TEXT, dark),
            end - 1,
            end,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        tv.text = builder
    }

    // ── attrBuf 评论恢复 ────────────────────────────────────────────────────────
    //
    // 通知层的删除动作被跳过后，微信仍会在下一次 SnsInfo 写入时把新 attrBuf 落库。
    // 新 attrBuf 里没有那条被删的评论，朋友圈读的就是它，于是界面照样看不到。
    // 这里在写入前把旧 attrBuf 里有、新 attrBuf 里没有的他人评论补回去。

    /** 返回补回的评论条数；0 表示无需恢复或无法恢复。 */
    internal fun restoreCommentsInAttrBuf(
        values: ContentValues,
        whereClause: String?,
        whereArgs: Array<String>?,
    ): Int {
        if (!active) return 0
        val key = when {
            values.containsKey("attrBuf") -> "attrBuf"
            values.containsKey("field_attrBuf") -> "field_attrBuf"
            else -> {
                probeRestore("no-attr-column")
                return 0
            }
        }
        probeRestore("hit-column:$key")
        val newBytes = runCatching { values.getAsByteArray(key) }.getOrNull() ?: return 0
        val oldBytes = when {
            !whereClause.isNullOrBlank() -> queryOldAttrBuf(whereClause, whereArgs)
            else -> values.snsIdOrNull()?.let { queryOldAttrBuf("snsId = ?", arrayOf(it.toString())) }
        } ?: run {
            probeRestore("no-old-attrBuf")
            return 0
        }
        val merged = mergeCommentBytes(oldBytes, newBytes) ?: run {
            probeRestore("no-merge")
            return 0
        }
        values.put(key, merged.second)
        WeLogger.i(TAG, "attrBuf restore: +${merged.first} comments")
        return merged.first
    }

    /** 恢复链路的节流探针：同一原因只记一次，避免刷屏。 */
    private val restoreProbes = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun probeRestore(reason: String) {
        if (restoreProbes.add(reason)) WeLogger.i(TAG, "attrBuf restore probe: $reason")
    }

    /** 整行回写时主键只在 values 里，两种列名都试。 */
    private fun ContentValues.snsIdOrNull(): Long? {
        for (name in listOf("snsId", "field_snsId")) {
            val value = runCatching { getAsLong(name) }.getOrNull() ?: continue
            if (value != 0L) return value
        }
        return null
    }

    private fun queryOldAttrBuf(whereClause: String, whereArgs: Array<String>?): ByteArray? {
        for (column in listOf("attrBuf", "field_attrBuf")) {
            val sql = "SELECT $column FROM SnsInfo WHERE $whereClause LIMIT 1"
            // SnsInfo 只在朋友圈库；主库查会报 no such table，最后再回退一次
            WeMomentsApi.querySnsDb(sql, whereArgs).firstOrNull()
                ?.get(column)?.let { return it as? ByteArray }
            val args = whereArgs?.map { it as Any }?.toTypedArray()
            val cursor = runCatching { WeDatabaseApi.rawQuery(sql, args) }.getOrNull() ?: continue
            cursor.use {
                if (it.moveToFirst() && !it.isNull(0)) return it.getBlob(0)
            }
        }
        return null
    }

    private fun mergeCommentBytes(oldBytes: ByteArray, newBytes: ByteArray): Pair<Int, ByteArray>? {
        val clazz = runCatching {
            ClassLoaders.HYBRID.loadClass(SNS_OBJECT_CLASS)
        }.getOrNull() ?: return null
        val oldObject = parseSnsObject(clazz, oldBytes) ?: return null
        val newObject = parseSnsObject(clazz, newBytes) ?: return null
        val oldComments = commentList(oldObject) ?: return null
        val newComments = commentList(newObject) ?: return null
        if (oldComments.isEmpty()) return null
        val self = AntiMomentsDelete.currentWxId()
        val newKeys = newComments.mapTo(LinkedHashSet()) { commentKey(it) }
        val restored = oldComments.filter { old ->
            if (commentKey(old) in newKeys) return@filter false
            if (self.isNotEmpty() && commentAuthor(old) == self) return@filter false
            true
        }
        if (restored.isEmpty()) return null
        newComments.addAll(restored)
        KavaReflector.writeField(newObject, "CommentCount", newComments.size)
        KavaReflector.writeField(newObject, "CommentUserListCount", newComments.size)
        val bytes = KavaReflector.invokeMethod(newObject, "toByteArray") as? ByteArray ?: return null
        return restored.size to bytes
    }

    private fun parseSnsObject(clazz: Class<*>, bytes: ByteArray): Any? {
        val constructor = KavaReflector.findConstructor(clazz) ?: return null
        val instance = KavaReflector.newInstance(constructor) ?: return null
        val parse = KavaReflector.findCompatibleMethod(instance.javaClass, "parseFrom", bytes) ?: return null
        if (!KavaReflector.invokeSuccessfully(parse, instance, bytes)) return null
        return instance
    }

    @Suppress("UNCHECKED_CAST")
    private fun commentList(snsObject: Any): MutableList<Any>? =
        KavaReflector.readField(snsObject, "CommentUserList") as? MutableList<Any>

    private fun commentAuthor(comment: Any): String =
        KavaReflector.readField(comment, "d") as? String ?: ""

    private fun commentKey(comment: Any): String {
        val contentField = commentContentField(comment)
        val serverId = firstPositive(comment, COMMENT_SERVER_ID_FIELDS)
        val localId = firstPositive(comment, COMMENT_LOCAL_ID_FIELDS)
        val createTime = firstPositive(comment, COMMENT_CREATE_TIME_FIELDS)
        val content = contentField?.let { KavaReflector.readField(comment, it) as? String }.orEmpty()
        return when {
            serverId > 0L -> "svr:$serverId"
            localId > 0L -> "local:$localId"
            else -> "fallback:${commentAuthor(comment)}:$createTime:$content"
        }
    }

    private fun commentContentField(comment: Any): String? =
        COMMENT_CONTENT_FIELDS.firstOrNull { KavaReflector.readField(comment, it) is String }

    private fun firstPositive(comment: Any, fieldNames: Array<String>): Long {
        for (name in fieldNames) {
            val value = (KavaReflector.readField(comment, name) as? Number)?.toLong() ?: 0L
            if (value > 0L) return value
        }
        return 0L
    }

    private const val SNS_OBJECT_CLASS = "com.tencent.mm.protocal.protobuf.SnsObject"
    private const val SNS_INFO_CLASS = "com.tencent.mm.plugin.sns.storage.SnsInfo"
    private const val COMMENT_VIEW_CLASS = "com.tencent.mm.plugin.sns.ui.improve.view.ImproveCommentView"
    private const val BADGE_TEXT = "已拦截"
    private val COMMENT_CONTENT_FIELDS = arrayOf("h", "m")
    private val COMMENT_CREATE_TIME_FIELDS = arrayOf("i", "n")
    private val COMMENT_LOCAL_ID_FIELDS = arrayOf("j", "m", "o", "n", "p")
    private val COMMENT_SERVER_ID_FIELDS = arrayOf("r", "u", "q", "t")
}
