package com.Johnny.wcx.features.items.moments

import android.content.ContentValues
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.Johnny.wcx.features.api.core.WeApi
import com.Johnny.wcx.features.api.core.WeDatabaseListenerApi
import com.Johnny.wcx.features.api.net.WeProtoData
import com.Johnny.wcx.features.api.ui.WeMomentsApi
import com.Johnny.wcx.features.core.ClickableFeature
import com.Johnny.wcx.features.core.Feature
import com.Johnny.wcx.preferences.WePrefs.Companion.prefOption
import com.Johnny.wcx.ui.content.AlertDialogContent
import com.Johnny.wcx.ui.content.Button
import com.Johnny.wcx.ui.content.m3.SwitchWidget
import com.Johnny.wcx.ui.utils.showComposeDialog
import com.Johnny.wcx.utils.WeLogger

@Feature(name = "朋友圈防撤回", categories = ["朋友圈"], description = "拦截他人朋友圈删除并添加标记")
object AntiMomentsDelete : ClickableFeature(), WeDatabaseListenerApi.IUpdateListener,
    WeDatabaseListenerApi.IDeleteFilter, WeDatabaseListenerApi.IUpdateFilter {

    private const val TAG = "AntiMomentsDelete"
    private const val TBL_SNS_INFO = "SnsInfo"
    const val INTERCEPT_MARKER = "[拦截删除]"

    /** 防删除自己的朋友圈：默认关（自己删除正常放行）。 */
    private var antiDeleteSelf by prefOption("moments_anti_delete_self", false)

    override fun onClick(context: ComponentActivity) {
        showComposeDialog(context) {
            var selfInput by remember { mutableStateOf(antiDeleteSelf) }
            AlertDialogContent(
                title = { Text("朋友圈防撤回") },
                text = {
                    SwitchWidget(
                        iconPlaceholder = true,
                        title = "防删除自己的朋友圈",
                        description = "开启后自己删除的朋友圈也会被拦截保留；关闭时自己删除正常放行",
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

    override fun onUpdate(table: String, values: ContentValues, whereClause: String?, whereArgs: Array<String>?, conflictAlgorithm: Int) {
        try {
            when (table) {
                TBL_SNS_INFO -> handleSnsRecord(values)
            }
        } catch (ex: Throwable) {
            WeLogger.e(TAG, "拦截处理异常", ex)
        }
    }

    /**
     * 8.0.80 别人删朋友圈/删评论走的是 `DELETE FROM SnsInfo`，只监听 update 等于空转。
     * 这里把 SnsInfo 的删除挡掉，行留在库里，信息流就还能看到。
     *
     * 放行的情况（其余一律拦）：
     * 1. 本模块「批量删除朋友圈」自己发起的删除（服务端已同意，不能拦）；
     * 2. 本人删除且「防删除自己的朋友圈」开关未开启（默认：自己的删除不拦）；
     * 3. 行已不可查 / sourceType==0（占位、广告、已失效），拦了没意义。
     */
    override fun allowDelete(table: String?, whereClause: String?, whereArgs: Array<String>?): Boolean {
        if (table == null || !table.equals(TBL_SNS_INFO, ignoreCase = true)) return true
        val args = whereArgs ?: return true
        if (args.isEmpty()) return true
        // Long.MAX_VALUE 是微信的「清空/占位」删除，不拦，避免卡住内部流程
        if (args.any { it == Long.MAX_VALUE.toString() }) return true
        val nums = args.mapNotNull { it.toLongOrNull() }
        if (nums.isEmpty()) return true

        if (nums.any { BatchDeleteMoments.isDeletingByUs(it) }) {
            WeLogger.i(TAG, "allow SnsInfo delete（本模块主动删除）: where=$whereClause args=${args.joinToString()}")
            return true
        }

        val arg = nums.first()
        val snsId = resolveSnsId(whereClause, arg) ?: return true
        if (snsId == 0L) return true

        // DAO 返回 null 不等于「行不在库里」：v349 与 12-01 18:07:13 的日志都出现过
        // 「DAO 查不到 → 放行 → 行被真删掉 → 后续 blocked 拦的都是不存在的行」。
        // 这里用 raw SQL 兜底确认一次，只有库里确实没有这行才放行。
        val daoInfo = WeMomentsApi.getSnsInfoBySnsId(snsId)
        val source = if (daoInfo != null) "dao" else "raw"
        val row = if (daoInfo != null) {
            SnsRow(readStringField(daoInfo, "field_userName"), readIntField(daoInfo, "field_sourceType"))
        } else {
            querySnsRow(snsId)
        }
        if (row == null) {
            WeLogger.i(TAG, "allow SnsInfo delete（库里没有这行）: where=$whereClause args=${args.joinToString()}")
            return true
        }
        if (row.sourceType == 0) {
            WeLogger.i(TAG, "allow SnsInfo delete（sourceType=0）: sns=$snsId via=$source")
            return true
        }

        val owner = row.owner
        val self = runCatching { WeApi.selfWxId }.getOrNull()
        if (!antiDeleteSelf && !self.isNullOrEmpty() && owner == self) {
            WeLogger.i(TAG, "allow SnsInfo delete（本人删除，开关未开启拦截）: sns=$snsId")
            return true
        }

        WeLogger.i(
            TAG,
            "blocked SnsInfo delete（他人删除）: sns=$snsId owner=$owner antiSelf=$antiDeleteSelf via=$source " +
                "where=$whereClause args=${args.joinToString()}"
        )
        scheduleAfterBlockCheck(snsId)
        return false
    }

    /** SnsInfo 的内容列。attrBuf 是整条动态的 protobuf，被改成短值就等于「内容被抹掉」。 */
    private const val ATTR_BUF = "attrBuf"

    /** 低于这个字节数就认为不是一条正常动态内容（正常动态的 attrBuf 通常在数百字节以上）。 */
    private const val CONTENT_MIN_BYTES = 64

    /**
     * 删动态的第二种形态：DELETE 被我们挡住之后，微信会把内容列 update 成「已删除」的短值。
     * 行还在（alive=true 已验证），但重进时间线读到的是空内容，观感就是「删掉了」。
     *
     * 这里不取消本次 update（那样会连带丢掉点赞数/评论数等状态），只把被抹掉的 attrBuf 回填成
     * 库里的旧值：其余列照常刷新，内容保留。
     */
    override fun beforeUpdate(
        table: String,
        values: ContentValues,
        whereClause: String?,
        whereArgs: Array<String>?,
    ) {
        if (!table.equals(TBL_SNS_INFO, ignoreCase = true)) return
        if (!values.containsKey(ATTR_BUF)) return
        val where = whereClause ?: return
        val fresh = runCatching { values.getAsByteArray(ATTR_BUF) }.getOrNull()
        val freshLen = fresh?.size ?: 0
        if (freshLen >= CONTENT_MIN_BYTES) return
        val old = readAttrBuf(where, whereArgs) ?: return
        if (old.buf.size < CONTENT_MIN_BYTES * 2 || old.buf.size < freshLen * 2) return
        // 本模块主动批量删除 / 本人删除且开关未开：不回填，否则数据永远清不掉。
        if (old.snsId != 0L && BatchDeleteMoments.isDeletingByUs(old.snsId)) {
            WeLogger.i(TAG, "update restore skipped（本模块主动删除）: sns=${old.snsId}")
            return
        }
        val self = runCatching { WeApi.selfWxId }.getOrNull()
        if (!antiDeleteSelf && !self.isNullOrEmpty() && old.owner == self) {
            WeLogger.i(TAG, "update restore skipped（本人删除，开关未开启）: sns=${old.snsId}")
            return
        }
        values.put(ATTR_BUF, old.buf)
        WeLogger.i(
            TAG,
            "update restore: table=SnsInfo sns=${old.snsId} owner=${old.owner} " +
                "attrBuf ${freshLen}B -> ${old.buf.size}B where=$where args=${whereArgs?.joinToString()}"
        )
    }

    private class OldRow(val buf: ByteArray, val snsId: Long, val owner: String)

    private fun readAttrBuf(where: String, whereArgs: Array<String>?): OldRow? = runCatching {
        val args: Array<Any>? = whereArgs?.map { it as Any }?.toTypedArray()
        WeMomentsApi.querySnsDb(
            "SELECT $ATTR_BUF, snsId, userName FROM $TBL_SNS_INFO WHERE $where",
            args
        )?.use { c ->
            if (!c.moveToFirst() || c.isNull(0)) return@use null
            OldRow(
                c.getBlob(0),
                if (c.isNull(1)) 0L else c.getLong(1),
                if (c.isNull(2)) "" else c.getString(2)
            )
        }
    }.onFailure { WeLogger.w(TAG, "读旧 attrBuf 失败: $where", it) }.getOrNull()

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val pendingChecks = java.util.concurrent.ConcurrentHashMap<Long, Boolean>()

    /**
     * 拦下之后再回查一次：日志说「blocked」不等于行真的还在。
     * 12-01 用户实测「自己删动态」仍从界面消失，而日志里三次都是 blocked，
     * 只有回查能区分「拦住了但界面另有缓存」和「根本没拦住」。
     */
    private fun scheduleAfterBlockCheck(snsId: Long) {
        if (pendingChecks.putIfAbsent(snsId, true) != null) return
        runCatching {
            mainHandler.postDelayed({
                pendingChecks.remove(snsId)
                val row = querySnsRow(snsId)
                WeLogger.i(
                    TAG,
                    "after-block check: sns=$snsId alive=${row != null} owner=${row?.owner} sourceType=${row?.sourceType}"
                )
            }, 1500)
        }
    }

    /** DAO 查不到时的兜底行：直接读 SnsInfo 表。 */
    private class SnsRow(val owner: String?, val sourceType: Int?)

    private fun querySnsRow(snsId: Long): SnsRow? = runCatching {
        WeMomentsApi.querySnsDb("SELECT userName, sourceType FROM SnsInfo WHERE snsId=?", arrayOf<Any>(snsId))
            ?.use { cursor ->
                if (!cursor.moveToFirst()) return@use null
                SnsRow(cursor.getString(0), if (cursor.isNull(1)) null else cursor.getInt(1))
            }
    }.getOrElse {
        WeLogger.w(TAG, "兜底查 SnsInfo 失败: ${it.message}")
        null
    }

    /** delete 的 where 既有 `snsId=?` 也有 `SnsInfo.rowid = ?`，后者要回查一次拿 snsId。 */
    private fun resolveSnsId(whereClause: String?, arg: Long): Long? {
        val w = whereClause?.lowercase() ?: return null
        if (w.contains("rowid")) {
            val cursor = WeMomentsApi.querySnsDb("SELECT snsId FROM SnsInfo WHERE rowid=?", arrayOf(arg)) ?: return null
            cursor.use { if (it.moveToFirst()) return it.getLong(0) }
            return null
        }
        if (w.contains("snsid")) return arg
        return null
    }

    private fun readIntField(obj: Any?, name: String): Int? = readField(obj, name) as? Int

    private fun readStringField(obj: Any?, name: String): String? = readField(obj, name) as? String

    private fun readField(obj: Any?, name: String): Any? {
        if (obj == null) return null
        return runCatching {
            var c: Class<*>? = obj.javaClass
            while (c != null && c != Any::class.java) {
                runCatching { c.getDeclaredField(name).apply { isAccessible = true }.get(obj) }
                    .getOrNull()?.let { return it }
                c = c.superclass
            }
            null
        }.getOrNull()
    }

    override fun onEnable() {
        WeDatabaseListenerApi.addListener(this)
        WeLogger.i(TAG, "enabled: 已注册 SnsInfo 更新监听 + 删除拦截, antiDeleteSelf=$antiDeleteSelf")
    }

    override fun onDisable() {
        WeDatabaseListenerApi.removeListener(this)
    }

    private fun handleSnsRecord(values: ContentValues) {
        val typeVal = values.get("type") as? Int ?: return
        val sourceVal = values.get("sourceType") as? Int ?: return

        if (!MomentsContentType.allTypeIds.contains(typeVal)) return
        if (sourceVal != 0) return

        val kindName = MomentsContentType.fromId(typeVal)?.displayName ?: "Unknown[$typeVal]"

        // 移除来源
        values.remove("sourceType")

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
