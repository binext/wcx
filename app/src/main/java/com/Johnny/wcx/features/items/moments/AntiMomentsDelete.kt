package com.Johnny.wcx.features.items.moments

import android.content.ContentValues
import com.Johnny.wcx.features.api.core.WeDatabaseListenerApi
import com.Johnny.wcx.features.api.net.WeProtoData
import com.Johnny.wcx.features.core.Feature
import com.Johnny.wcx.features.core.SwitchFeature
import com.Johnny.wcx.utils.WeLogger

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

    override fun onEnable() {
        WeDatabaseListenerApi.addListener(this)
        // 上一版用户反馈「朋友圈防撤回突然失效」，日志里这条一行都没有，先确认监听到底有没有装上。
        WeLogger.i(TAG, "enabled: 已注册 SnsInfo 更新监听 + 删除拦截")
    }

    /**
     * 别人删朋友圈时，微信是把 SnsInfo 行 DELETE 掉（不是 update），所以以前只监听 update
     * 等于什么都没拦。这里把 SnsInfo 的删除直接挡掉，行留在库里，信息流里就还能看到历史。
     * 自己主动删除朋友圈也会走同一条路径，需要临时放行时用 [withBypass]。
     */
    override fun allowDelete(table: String?, whereClause: String?, whereArgs: Array<String>?): Boolean {
        if (table == null || !table.equals(TBL_SNS_INFO, ignoreCase = true)) return true
        if (bypassDelete.get() == true) return true
        // 我们自己发起的删除（批量删除朋友圈）服务端已经同意了，本地这条 delete 不能再拦，
        // 否则用户点了删除、列表里那条却还在。
        val byUs = whereArgs?.any { arg -> arg.toLongOrNull()?.let { BatchDeleteMoments.isDeletingByUs(it) } == true } == true
        if (byUs) {
            WeLogger.i(TAG, "allow SnsInfo delete（本模块主动删除）: where=$whereClause args=${whereArgs?.joinToString()}")
            return true
        }
        WeLogger.i(TAG, "blocked SnsInfo delete: where=$whereClause args=${whereArgs?.joinToString()}")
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
