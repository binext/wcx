package com.Johnny.wcx.features.items.moments

import android.content.ContentValues
import com.Johnny.wcx.features.api.core.WeDatabaseListenerApi
import com.Johnny.wcx.features.api.net.WeProtoData
import com.Johnny.wcx.features.api.ui.WeMomentsApi
import com.Johnny.wcx.features.core.Feature
import com.Johnny.wcx.features.core.SwitchFeature
import com.Johnny.wcx.utils.WeLogger
import dev.ujhhgtg.reflekt.utils.toClass
import java.lang.reflect.Field

@Feature(name = "朋友圈防撤回", categories = ["朋友圈"], description = "拦截他人朋友圈删除并添加标记")
object AntiMomentsDelete : SwitchFeature(), WeDatabaseListenerApi.IUpdateListener,
    WeDatabaseListenerApi.IDeleteFilter {

    private const val TAG = "AntiMomentsDelete"
    private const val TBL_SNS_INFO = "SnsInfo"
    const val INTERCEPT_MARKER = "[拦截删除]"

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
     * 放行的三种情况（其余一律拦）：
     * 1. 本模块「批量删除朋友圈」自己发起的删除（服务端已同意，不能拦）；
     * 2. 本人刚在朋友圈界面点删除——微信会先把 snsId 放进 ImproveDataUIC.u 这个 UI 本地删除队列；
     * 3. 行已不可查 / sourceType==0（占位、广告、已失效），拦了没意义。
     */
    override fun allowDelete(table: String?, whereClause: String?, whereArgs: Array<String>?): Boolean {
        if (table == null || !table.equals(TBL_SNS_INFO, ignoreCase = true)) return true
        if (bypassDelete.get() == true) return true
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

        if (isSelfUiDeleting(snsId)) {
            WeLogger.i(TAG, "allow SnsInfo delete（本人操作）: sns=$snsId")
            return true
        }

        val info = WeMomentsApi.getSnsInfoBySnsId(snsId)
        if (info == null) {
            WeLogger.i(TAG, "allow SnsInfo delete（行不可查）: where=$whereClause args=${args.joinToString()}")
            return true
        }
        if (readIntField(info, "field_sourceType") == 0) {
            WeLogger.i(TAG, "allow SnsInfo delete（sourceType=0）: sns=$snsId")
            return true
        }

        WeLogger.i(
            TAG,
            "blocked SnsInfo delete（他人删除）: sns=$snsId owner=${readStringField(info, "field_userName")} " +
                "where=$whereClause args=${args.joinToString()}"
        )
        return false
    }

    private val bypassDelete = ThreadLocal<Boolean>()

    /** 明确要真的删掉某行时（例如用户主动删除、批量清理）用它临时放行。 */
    fun <T> withBypass(block: () -> T): T {
        val old = bypassDelete.get()
        bypassDelete.set(true)
        return try {
            block()
        } finally {
            bypassDelete.set(old)
        }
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

    /**
     * ImproveDataUIC.u：本人点删除时微信先把 snsId 塞进这个 UI 删除队列，
     * 服务端同步下来的「别人删」不会进队列 —— 用它区分自己删和他人删。
     */
    private val uiDeleteQueueField: Field? by lazy {
        runCatching {
            "com.tencent.mm.plugin.sns.ui.improve.component.data.ImproveDataUIC"
                .toClass().getDeclaredField("u").apply { isAccessible = true }
        }.getOrElse {
            WeLogger.w(TAG, "ImproveDataUIC.u 未解析，本人删除将无法放行", it)
            null
        }
    }

    private fun isSelfUiDeleting(snsId: Long): Boolean {
        val f = uiDeleteQueueField ?: return false
        return runCatching { (f.get(null) as? List<*>)?.contains(snsId) == true }.getOrElse { false }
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
        WeLogger.i(TAG, "enabled: 已注册 SnsInfo 更新监听 + 删除拦截")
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
