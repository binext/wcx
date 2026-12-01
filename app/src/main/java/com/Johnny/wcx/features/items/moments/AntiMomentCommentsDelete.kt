package com.Johnny.wcx.features.items.moments

import android.content.ContentValues
import android.database.Cursor
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import dev.ujhhgtg.reflekt.reflekt
import dev.ujhhgtg.reflekt.utils.Modifiers
import dev.ujhhgtg.reflekt.utils.isBuiltin
import com.Johnny.wcx.dexkit.abc.IResolveDex
import com.Johnny.wcx.dexkit.dsl.dexMethod
import com.Johnny.wcx.features.api.core.WeApi
import com.Johnny.wcx.features.api.core.WeDatabaseListenerApi
import com.Johnny.wcx.features.api.ui.WeMomentsApi
import com.Johnny.wcx.features.api.net.models.protobuf.SnsCommentActionProto
import com.Johnny.wcx.features.core.ClickableFeature
import com.Johnny.wcx.features.core.Feature
import com.Johnny.wcx.features.items.moments.AntiMomentCommentsDelete.INTERCEPTED_FLAG
import com.Johnny.wcx.features.items.moments.AntiMomentCommentsDelete.INTERCEPT_MARKER
import com.Johnny.wcx.preferences.WePrefs.Companion.prefOption
import com.Johnny.wcx.ui.content.AlertDialogContent
import com.Johnny.wcx.ui.content.Button
import com.Johnny.wcx.ui.content.m3.SwitchWidget
import com.Johnny.wcx.ui.utils.showComposeDialog
import com.Johnny.wcx.utils.WeLogger
import com.Johnny.wcx.utils.reflection.BString
import com.Johnny.wcx.utils.reflection.StrArr
import com.Johnny.wcx.utils.reflection.int

@Feature(name = "朋友圈评论防撤回", categories = ["朋友圈"], description = "拦截朋友圈评论删除并添加标记")
object AntiMomentCommentsDelete : ClickableFeature(), IResolveDex, WeDatabaseListenerApi.IDeleteFilter,
    WeDatabaseListenerApi.IUpdateFilter {

    private const val TAG = "AntiMomentCommentsDelete"

    /** 防删除自己的评论：默认关（自己删评论正常放行）。 */
    private var antiDeleteSelf by prefOption("moments_comments_anti_delete_self", false)

    override fun onClick(context: ComponentActivity) {
        showComposeDialog(context) {
            var selfInput by remember { mutableStateOf(antiDeleteSelf) }
            AlertDialogContent(
                title = { Text("朋友圈评论防撤回") },
                text = {
                    SwitchWidget(
                        iconPlaceholder = true,
                        title = "防删除自己的评论",
                        description = "开启后自己删除的评论也会被拦截保留；关闭时自己删评论正常放行",
                        checked = selfInput,
                        onCheckedChange = {
                            selfInput = it
                            antiDeleteSelf = it
                        },
                    )
                },
                confirmButton = { Button(onClick = { onDismiss() }) { Text("确定") } },
            )
        }
    }

    // Bit 8 (value 256) — unused by WeChat; persists the "intercepted" state in the DB.
    private const val INTERCEPTED_FLAG = 256

    private const val SNS_COMMENT = "SnsComment"

    /** 评论的动作列。删除评论时微信会把它 update 成「已删除」的短值。 */
    private const val CUR_ACTION_BUF = "curActionBuf"

    /** 低于这个字节数视为被抹掉（正常评论的 curActionBuf 是内容 protobuf，不会这么短）。 */
    private const val COMMENT_BUF_MIN_BYTES = 8

    /**
     * 本次 SnsComment 删除是否要拦下。
     *
     * 8.0.80 上 deleteComment / deleteBySnsId 的返回值不是 boolean，`param.result = true`
     * 根本不会生效（12-01 18:08:05、18:09:24 两条日志实证：标记打了、评论照样没了）。
     * 取消删除只能落到 DB 层。上层判定完成后把结论放这里，底层 delete()/execSQL 读它。
     * null = 不是我们发起的删除（微信自己的清理），保持放行，避免误伤。
     */
    private val blockSnsCommentDelete = ThreadLocal<Boolean>()

    /**
     * DB 层兜底：拦 SnsComment 的 `delete(table, where, args)`。
     * 只有上层明确判定「要拦」时才生效，其余一律放行。
     */
    override fun allowDelete(table: String?, whereClause: String?, whereArgs: Array<String>?): Boolean {
        if (table?.equals(SNS_COMMENT, ignoreCase = true) != true) return true
        val block = blockSnsCommentDelete.get()
        // 无论拦不拦都记一行：v352 上「拦不住」是因为这条路径压根没被走到，
        // 而之前的日志只在 block==true 时才打，等于把「走过但没拦」和「没走」混成一团。
        WeLogger.i(
            TAG,
            "delete(SnsComment) 请求: block=$block thread=${Thread.currentThread().name} " +
                "where=$whereClause args=${whereArgs?.joinToString()}"
        )
        if (block != true) return true
        WeLogger.i(TAG, "blocked SnsComment delete（DB 层）: where=$whereClause args=${whereArgs?.joinToString()}")
        whereClause?.let { scheduleAfterBlockCheck(SNS_COMMENT, it, whereArgs) }
        return false
    }

    /**
     * 删评论的第二种形态（日志实锤）：`update SnsComment keys=[curActionBuf, commentflag]`。
     * 我们注入的拦截标记会被这次 update 直接覆盖，评论随即变没。
     *
     * 回填策略与 SnsInfo 一致：只把被抹成空/极短的 curActionBuf 换回旧值，其他列照常刷新。
     */
    override fun beforeUpdate(
        table: String,
        values: ContentValues,
        whereClause: String?,
        whereArgs: Array<String>?,
    ) {
        if (!table.equals(SNS_COMMENT, ignoreCase = true)) return
        if (!values.containsKey(CUR_ACTION_BUF)) return
        val where = whereClause ?: return
        val fresh = runCatching { values.getAsByteArray(CUR_ACTION_BUF) }.getOrNull()
        val freshLen = fresh?.size ?: 0
        if (freshLen >= COMMENT_BUF_MIN_BYTES) return
        val old = readActionBuf(where, whereArgs) ?: return
        if (old.size < COMMENT_BUF_MIN_BYTES * 2 || old.size < freshLen * 2) return
        values.put(CUR_ACTION_BUF, old)
        WeLogger.i(
            TAG,
            "update restore: table=SnsComment curActionBuf ${freshLen}B -> ${old.size}B where=$where " +
                "args=${whereArgs?.joinToString()}"
        )
    }

    private fun readActionBuf(where: String, whereArgs: Array<String>?): ByteArray? = runCatching {
        val args: Array<Any>? = whereArgs?.map { it as Any }?.toTypedArray()
        WeMomentsApi.querySnsDb("SELECT $CUR_ACTION_BUF FROM $SNS_COMMENT WHERE $where", args)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getBlob(0) else null
        }
    }.onFailure { WeLogger.w(TAG, "读旧 curActionBuf 失败: $where", it) }.getOrNull()

    private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }
    private val pendingChecks = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /**
     * 拦下之后回查：这张表里还能不能查到符合条件的行。
     * 「打了 blocked 但评论照样没了」和「评论其实还在、只是界面缓存」必须靠这一步分开。
     */
    private fun scheduleAfterBlockCheck(table: String, whereClause: String, whereArgs: Array<String>?) {
        val key = "$table|$whereClause|${whereArgs?.joinToString()}"
        if (pendingChecks.putIfAbsent(key, true) != null) return
        runCatching {
            mainHandler.postDelayed({
                pendingChecks.remove(key)
                WeLogger.i(
                    TAG,
                    "after-block check: table=$table where=$whereClause args=${whereArgs?.joinToString()} " +
                        "alive=${countRows(table, whereClause, whereArgs)}"
                )
            }, 1500)
        }
    }

    /** 走 Sns 库的独立查询，避开 DAO 缓存。 */
    private fun countRows(table: String, whereClause: String, whereArgs: Array<String>?): String = runCatching {
        val args: Array<Any>? = whereArgs?.map { it as Any }?.toTypedArray()
        WeMomentsApi.querySnsDb("SELECT count(*) FROM $table WHERE $whereClause", args)?.use { c ->
            if (c.moveToFirst()) c.getLong(0).toString() else "no-row"
        } ?: "null-cursor"
    }.getOrElse { "failed(${it.message})" }

    // Share the same marker string as the moments-level feature.
    private val INTERCEPT_MARKER get() = AntiMomentsDelete.INTERCEPT_MARKER

    // ── dex matchers ────────────────────────────────────────────────────────────

    // Safety-net: low-level SQL executor inside SnsSqliteDB / SnsCommentStorage
    private val methodSnsSqliteDbExecSql1 by dexMethod {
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
    private val methodSnsCommentStorageDeleteComment by dexMethod {
        matcher {
            usingEqStrings("deleteComment", "com.tencent.mm.plugin.sns.storage.SnsCommentStorage")
        }
    }

    // SnsCommentStorage.deleteBySnsId(snsId)
    private val methodSnsCommentStorageDeleteCommentBySnsId by dexMethod {
        matcher {
            usingEqStrings("deleteBySnsId", "com.tencent.mm.plugin.sns.storage.SnsCommentStorage")
        }
    }

    // SnsComment.setCommentDelFlag() — prevents WeChat's in-memory soft-delete flag
    private val methodSnsCommentSetCommentDelFlag by dexMethod {
        matcher {
            usingEqStrings("setCommentDelFlag", "com.tencent.mm.plugin.sns.storage.SnsComment")
        }
    }

    // SnsComment.convertFrom(Cursor) — called when WeChat reads a comment row from DB
    private val methodSnsCommentConvertFromCursor by dexMethod {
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

    /** 取本次删除命中的评论作者；空列表 = 没命中行，null = 查询失败。 */
    private fun commentAuthors(
        param: XC_MethodHook.MethodHookParam,
        whereClause: String,
        whereArgs: Array<String>,
    ): List<String>? = runCatching {
        val cursor = rawQuery(param, "SELECT userName FROM $SNS_COMMENT WHERE $whereClause", whereArgs)
        cursor.use { c ->
            val out = ArrayList<String>()
            while (c.moveToNext()) out.add(c.getString(0).orEmpty())
            out
        }
    }.getOrElse {
        WeLogger.w(TAG, "查评论作者失败，按非本人处理: ${it.message}")
        null
    }

    // ── hooks ────────────────────────────────────────────────────────────────────

    override fun onEnable() {
        WeLogger.i(TAG, "enabling: 评论删除拦截, antiDeleteSelf=$antiDeleteSelf")
        // DB 层过滤器：delete(table, where, args) 这条路径用 result=0 取消，一定有效。
        WeDatabaseListenerApi.addListener(this)
        // Safety net: block any raw DELETE SQL that bypasses the storage methods.
        // 8.0.80 的 execSQL 返回类型不是 boolean，这里不再设 result，
        // 改为把 SQL 改写成不命中任何行（表名参数是 SnsComment 时才动）。
        listOf(
            methodSnsSqliteDbExecSql1,
            methodSnsSqliteDbExecSql2
        ).forEach { matcher ->
            if (matcher.isPlaceholder) return@forEach
            matcher.hookBefore {
                val table = args.getOrNull(0) as? String
                val sql = args.getOrNull(1) as? String
                if (table == null || sql == null || !table.equals(SNS_COMMENT, ignoreCase = true)) {
                    // 签名诊断：如果 arg0 本身就是完整 SQL，说明这个 execSQL 重载不是 (table, sql)，
                    // 记录一次，免得拦截点加错位置还以为已经生效。
                    if (table != null && table.lowercase().let { it.contains("delete") && it.contains("snscomment") }) {
                        WeLogger.i(TAG, "execSQL 签名与假设不同: arg0=${table.take(90)}")
                    }
                    return@hookBefore
                }
                if (!sql.lowercase().contains("delete from")) return@hookBefore

                val block = blockSnsCommentDelete.get()
                blockSnsCommentDelete.remove()
                if (block != true) {
                    WeLogger.i(TAG, "execSQL 放行: ${sql.take(90)}")
                    return@hookBefore
                }
                args[1] = "delete from $SNS_COMMENT where 0"
                WeLogger.i(TAG, "execSQL 改写拦截: ${sql.take(90)}")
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
        methodSnsCommentConvertFromCursor.hookAfter {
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
        methodSnsCommentStorageDeleteComment.hookBefore {
            val snsId = args[0] as Long
            val commentSvrId = args[1] as Long
            markAndBlockDelete(
                param = this,
                whereClause = "snsID = ? AND commentSvrID = ?",
                whereArgs = arrayOf(snsId.toString(), commentSvrId.toString()),
            )
        }
        methodSnsCommentStorageDeleteComment.hookAfter { blockSnsCommentDelete.remove() }

        // deleteBySnsId(snsId: Long) — all comments on a moment
        methodSnsCommentStorageDeleteCommentBySnsId.hookBefore {
            val snsId = args[0] as Long
            markAndBlockDelete(
                param = this,
                whereClause = "snsID = ?",
                whereArgs = arrayOf(snsId.toString()),
            )
        }
        methodSnsCommentStorageDeleteCommentBySnsId.hookAfter { blockSnsCommentDelete.remove() }

        // 写方法全量打点：v351/v352/v353 三版都只看到 intercepted 标记、看不到真正写库的调用，
        // 说明我们猜的通道一直是错的。把两个类上所有写方法都挂一行日志（只记录，不改行为），
        // 一次操作就能看清 8.0.80 删评论实际走了哪条路。
        runCatching { traceCommentWriteCalls() }.onFailure { WeLogger.w(TAG, "写方法打点失败: $it") }
    }

    /**
     * 给 SnsCommentStorage / SnsSqliteDB 上的写方法各挂一行日志。
     *
     * SnsCommentStorage 内部的均为评论写操作（无条件记录）；SnsSqliteDB 是公共 SQL 执行器，
     * 只在参数里出现 sns 时才记，避免刷屏。
     */
    private fun traceCommentWriteCalls() {
        val classes = listOfNotNull(
            runCatching { methodSnsCommentStorageDeleteComment.method.declaringClass }.getOrNull(),
            runCatching { methodSnsSqliteDbExecSql1.method.declaringClass }.getOrNull(),
        ).distinct()
        classes.forEach { clazz ->
            val isCommentStorage = clazz.name.contains("SnsCommentStorage")
            val methods = clazz.declaredMethods.filter { m ->
                val n = m.name.lowercase()
                n.contains("delete") || n.contains("update") || n.contains("insert") || n.contains("replace")
            }
            WeLogger.i(
                TAG,
                "写方法打点 ${clazz.name}: ${methods.size} 个 -> " +
                    methods.joinToString { "${it.name}/${it.parameterTypes.size}" }
            )
            methods.forEach { m ->
                runCatching {
                    XposedBridge.hookMethod(m, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            runCatching {
                                val brief = param.args.map { (it?.toString()?.take(60)).orEmpty() }
                                if (!isCommentStorage && brief.none { it.contains("sns", ignoreCase = true) }) return
                                WeLogger.i(
                                    TAG,
                                    "storage call: ${m.name}/${m.parameterTypes.size} " +
                                        "thread=${Thread.currentThread().name} args=$brief"
                                )
                            }.onFailure { WeLogger.e(TAG, "storage call 记录失败", it) }
                        }
                    })
                }
            }
        }
    }

    override fun onDisable() {
        WeDatabaseListenerApi.removeListener(this)
    }

    // ── core logic ───────────────────────────────────────────────────────────────

    /**
     * Iterates over every comment matching [whereClause], injects [INTERCEPT_MARKER] into
     * the text field of the curActionBuf protobuf, sets [INTERCEPTED_FLAG] in commentflag,
     * persists both back to DB, then hands the verdict to [blockSnsCommentDelete] so the
     * DB-level hooks (delete() filter / execSQL rewrite) can actually cancel the deletion.
     *
     * Uses rowid for per-row updates so that each comment's curActionBuf is updated
     * independently (important for deleteBySnsId which may match many rows).
     */
    private fun markAndBlockDelete(
        param: XC_MethodHook.MethodHookParam,
        whereClause: String,
        whereArgs: Array<String>,
    ) {
        // 自己的评论 + 开关未开启拦截 → 交给微信正常删除
        val self = runCatching { WeApi.selfWxId }.getOrNull()
        if (!antiDeleteSelf && !self.isNullOrEmpty()) {
            val authors = commentAuthors(param, whereClause, whereArgs)
            if (authors != null && authors.isNotEmpty() && authors.all { it == self }) {
                blockSnsCommentDelete.set(false)
                WeLogger.i(TAG, "allow comment delete（本人删除，开关未开启拦截）: $whereClause / ${whereArgs.toList()}")
                return
            }
        }

        // 判定要拦：告诉底层 delete()/execSQL 这条删除必须挡下。
        blockSnsCommentDelete.set(true)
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
        // 老做法：方法返回 boolean 时用 result=true 取消。8.0.80 上两条删除方法都不是
        // boolean 返回，这里只是给老版本留的兜底；实际取消靠上面 blockSnsCommentDelete
        // 配合 DB 层 allowDelete / execSQL 改写。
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
