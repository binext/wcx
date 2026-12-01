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
import dev.ujhhgtg.reflekt.reflekt
import dev.ujhhgtg.reflekt.utils.Modifiers
import dev.ujhhgtg.reflekt.utils.isBuiltin
import com.Johnny.wcx.dexkit.abc.IResolveDex
import com.Johnny.wcx.dexkit.dsl.dexMethod
import com.Johnny.wcx.features.api.core.WeApi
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
object AntiMomentCommentsDelete : ClickableFeature(), IResolveDex {

    private const val TAG = "AntiMomentCommentsDelete"

    /** 防删除自己的评论：默认关（自己删评论正常放行）。日志定性后再评估默认值。 */
    private var antiDeleteSelf by prefOption("moments_comments_anti_delete_self", false)

    /** 诊断用：SnsComment 列名只打印一次。 */
    @Volatile
    private var colsLogged = false

    /** 评论作者列候选名（8.0.80 实际列名以运行时日志为准）。 */
    private val AUTHOR_COLS = listOf("userName", "commentUser", "talker", "fromUserName", "commentUserName")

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

    // ── hooks ────────────────────────────────────────────────────────────────────

    override fun onEnable() {
        WeLogger.i(TAG, "enabled: antiDeleteSelf=$antiDeleteSelf")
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
                    WeLogger.i(TAG, "diag execSQL delete on SnsComment: $sql")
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

        // deleteBySnsId(snsId: Long) — all comments on a moment
        methodSnsCommentStorageDeleteCommentBySnsId.hookBefore {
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
        var block = true
        try {
            val cursor = rawQuery(
                param,
                "SELECT * FROM $SNS_COMMENT WHERE $whereClause",
                whereArgs,
            )
            cursor.use { c ->
                if (!colsLogged) {
                    colsLogged = true
                    WeLogger.i(TAG, "diag SnsComment columns: ${c.columnNames.joinToString()}")
                }
                val rowIdIdx = c.getColumnIndex("rowid")
                val bufIdx = c.getColumnIndex("curActionBuf")
                val flagIdx = c.getColumnIndex("commentflag")
                val authorIdx = AUTHOR_COLS.firstNotNullOfOrNull { name ->
                    c.getColumnIndex(name).takeIf { it >= 0 }
                } ?: -1
                if (authorIdx < 0) {
                    WeLogger.w(TAG, "diag: SnsComment 未识别到作者列，按全拦处理")
                }
                val self = WeApi.selfWxId
                val rows = ArrayList<CommentRow>()
                while (c.moveToNext()) {
                    rows.add(
                        CommentRow(
                            rowId = if (rowIdIdx >= 0) c.getLong(rowIdIdx) else -1L,
                            buf = if (bufIdx >= 0) c.getBlob(bufIdx) else null,
                            flag = if (flagIdx >= 0) c.getInt(flagIdx) else 0,
                            author = if (authorIdx >= 0) c.getString(authorIdx) else null,
                        )
                    )
                }
                // 全是自己的评论且开关关 → 放行删除，不标记。
                if (rows.isNotEmpty() && authorIdx >= 0 && self.isNotEmpty() && !antiDeleteSelf &&
                    rows.all { it.author == self }
                ) {
                    block = false
                    WeLogger.i(TAG, "allow SnsComment delete（自己的评论，开关关）: ${whereArgs.toList()}")
                } else {
                    for (r in rows) {
                        if (r.rowId < 0) continue
                        // Skip if already marked (idempotent).
                        if (r.flag and INTERCEPTED_FLAG != 0) continue
                        // 混合删除时自己的评论不标记（开关关）。
                        if (!antiDeleteSelf && authorIdx >= 0 && self.isNotEmpty() && r.author == self) continue
                        val cv = ContentValues().apply {
                            put("curActionBuf", injectMarkerIntoBuf(r.buf))
                            put("commentflag", r.flag or INTERCEPTED_FLAG)
                        }
                        updateRow(param, SNS_COMMENT, cv, "rowid = ?", arrayOf(r.rowId.toString()))
                    }
                }
            }
        } catch (e: Exception) {
            WeLogger.e(TAG, "markAndBlockDelete failed", e)
        }
        if (!block) return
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

    private class CommentRow(
        val rowId: Long,
        val buf: ByteArray?,
        val flag: Int,
        val author: String?,
    )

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
