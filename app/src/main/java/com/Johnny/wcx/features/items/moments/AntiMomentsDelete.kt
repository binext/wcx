package com.Johnny.wcx.features.items.moments

import android.app.Activity
import android.app.Application
import android.content.ContentValues
import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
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
import com.Johnny.wcx.preferences.WePrefs
import com.Johnny.wcx.preferences.WePrefs.Companion.prefOption
import com.Johnny.wcx.ui.content.AlertDialogContent
import com.Johnny.wcx.ui.content.Button
import com.Johnny.wcx.ui.content.m3.SwitchWidget
import com.Johnny.wcx.ui.utils.showComposeDialog
import com.Johnny.wcx.utils.HostInfo
import com.Johnny.wcx.utils.WeLogger
import java.util.WeakHashMap
import kotlin.math.ceil

@Feature(name = "朋友圈防撤回", categories = ["朋友圈"], description = "拦截他人朋友圈删除并添加标记")
object AntiMomentsDelete : ClickableFeature(), WeDatabaseListenerApi.IUpdateListener,
    WeDatabaseListenerApi.IDeleteFilter {

    private const val TAG = "AntiMomentsDelete"
    private const val TBL_SNS_INFO = "SnsInfo"
    private const val SNS_INFO_CLASS = "com.tencent.mm.plugin.sns.storage.SnsInfo"
    const val INTERCEPT_MARKER = "[拦截删除]"

    /** 防删除自己的朋友圈：默认关（自己删除正常放行）。日志定性后再评估默认值。 */
    private var antiDeleteSelf by prefOption("moments_anti_delete_self", false)

    // ── 保留标记（被拦下的 snsId，供角标渲染） ─────────────────────────────────
    private val retained = LinkedHashSet<Long>()
    private const val RETAIN_CAP = 5000

    private fun retKey(wxid: String) = "moments_retained_$wxid"

    @Synchronized
    private fun loadRetained() {
        retained.clear()
        val self = WeApi.selfWxId
        if (self.isEmpty()) return
        WePrefs.getStringSetOrDef(retKey(self), emptySet()).mapNotNull { it.toLongOrNull() }
            .forEach { retained.add(it) }
    }

    @Synchronized
    private fun retain(snsId: Long) {
        if (snsId == 0L || snsId == Long.MAX_VALUE) return
        if (!retained.add(snsId)) return
        while (retained.size > RETAIN_CAP) retained.remove(retained.first())
        val self = WeApi.selfWxId
        if (self.isNotEmpty()) {
            WePrefs.putStringSet(retKey(self), retained.map { it.toString() }.toSet())
        }
    }

    @Synchronized
    private fun isRetained(snsId: Long): Boolean = snsId in retained

    // ── 设置页 ────────────────────────────────────────────────────────────────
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

    override fun onEnable() {
        WeDatabaseListenerApi.addListener(this)
        loadRetained()
        registerBadgeLifecycle()
        WeLogger.i(TAG, "enabled: 已注册 SnsInfo 更新监听 + 删除拦截, antiDeleteSelf=$antiDeleteSelf, retained=${retained.size}")
    }

    /**
     * 别人删朋友圈时，微信把 SnsInfo 行 DELETE 掉，这里挡掉删行、把行留在库里。
     * 自己删（userName == 当前账号）默认放行；「防删除自己的朋友圈」开启时才拦。
     * 行不存在（如启动时 snsId=Long.MAX_VALUE 的占位清理）直接放行，不做无谓拦截。
     */
    override fun allowDelete(table: String?, whereClause: String?, whereArgs: Array<String>?): Boolean {
        if (table == null || !table.equals(TBL_SNS_INFO, ignoreCase = true)) return true
        if (bypassDelete.get() == true) return true
        val byUs = whereArgs?.any { arg -> arg.toLongOrNull()?.let { BatchDeleteMoments.isDeletingByUs(it) } == true } == true
        if (byUs) {
            WeLogger.i(TAG, "allow SnsInfo delete（本模块主动删除）: where=$whereClause args=${whereArgs?.joinToString()}")
            return true
        }
        val id = whereArgs?.firstOrNull()?.toLongOrNull()
        if (id == null) {
            WeLogger.i(TAG, "blocked SnsInfo delete（无法解析 id，保守拦截）: where=$whereClause")
            return false
        }
        val byRowid = whereClause?.contains("rowid", ignoreCase = true) == true
        val col = if (byRowid) "rowid" else "snsId"
        val cursor = runCatching {
            WeMomentsApi.querySnsDb("SELECT snsId, userName FROM $TBL_SNS_INFO WHERE $col=?", arrayOf<Any>(id))
        }.getOrNull()
        if (cursor == null) {
            WeLogger.i(TAG, "blocked SnsInfo delete（朋友圈库暂不可用，保守拦截）: where=$whereClause args=$id")
            return false
        }
        val row = cursor.use { if (it.moveToFirst()) it.getLong(0) to it.getString(1) else null }
        if (row == null) {
            WeLogger.i(TAG, "allow SnsInfo delete（行不存在/占位清理）: where=$whereClause args=$id")
            return true
        }
        val (snsId, owner) = row
        val self = WeApi.selfWxId
        if (self.isNotEmpty() && owner == self && !antiDeleteSelf) {
            WeLogger.i(TAG, "allow SnsInfo delete（自己的朋友圈，开关关）: sns=$snsId where=$whereClause")
            return true
        }
        retain(snsId)
        WeLogger.i(
            TAG,
            "blocked SnsInfo delete: where=$whereClause args=${whereArgs?.joinToString()} " +
                "sns=$snsId owner=$owner self=$self thread=${Thread.currentThread().name}"
        )
        scheduleAliveCheck(snsId)
        return false
    }

    /** 诊断：拦截 1.5s 后回查行是否还在，定性「自己删消失」是未覆盖路径还是 UI 层移除。 */
    private val mainHandler = Handler(Looper.getMainLooper())

    private fun scheduleAliveCheck(snsId: Long) {
        mainHandler.postDelayed({
            runCatching {
                val c = WeMomentsApi.querySnsDb(
                    "SELECT rowid, userName, sourceType, type FROM $TBL_SNS_INFO WHERE snsId=?",
                    arrayOf<Any>(snsId)
                )
                if (c == null) {
                    WeLogger.w(TAG, "diag alive sns=$snsId 库不可用")
                } else c.use {
                    if (it.moveToFirst()) {
                        WeLogger.i(
                            TAG,
                            "diag alive sns=$snsId rowid=${it.getLong(0)} owner=${it.getString(1)} " +
                                "src=${it.getInt(2)} type=${it.getInt(3)}"
                        )
                    } else {
                        WeLogger.i(TAG, "diag gone sns=$snsId（拦截后行仍消失，存在未覆盖的删除路径）")
                    }
                }
            }.onFailure { WeLogger.w(TAG, "diag alive sns=$snsId 查询异常", it) }
        }, 1500)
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
        unregisterBadgeLifecycle()
    }

    // ── 角标：胶囊「已拦截」，红系配色、完全不透明，不调暗内容 ─────────────────
    private class InterceptBadge(context: Context) : Drawable() {
        private val density = context.resources.displayMetrics.density
        private val dark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (dark) 0xFFEF9A9A.toInt() else 0xFFC62828.toInt()
            textSize = 10f * density * context.resources.configuration.fontScale
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (dark) 0xFF3E1C1C.toInt() else 0xFFFFCDD2.toInt()
        }
        private val fm = textPaint.fontMetrics
        private val w = ceil(10f * density + textPaint.measureText(TEXT))
        private val h = ceil(4f * density + (fm.descent - fm.ascent))

        override fun draw(canvas: Canvas) {
            val b = bounds
            val right = b.right - 4f * density
            val top = b.top + 4f * density
            val rect = RectF(right - w, top, right, top + h)
            canvas.drawRoundRect(rect, h / 2f, h / 2f, bgPaint)
            canvas.drawText(TEXT, rect.left + 5f * density, rect.top + 2f * density - fm.ascent, textPaint)
        }

        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

        companion object {
            private const val TEXT = "已拦截"
        }
    }

    private var lifecycleCallbacks: Application.ActivityLifecycleCallbacks? = null
    private val attachedBadges = WeakHashMap<View, Drawable>()
    private val preDrawListeners = WeakHashMap<View, ViewTreeObserver.OnPreDrawListener>()
    private var currentRoot: View? = null
    private var lastSweepAt = 0L
    private var retainedLoadedFor: String? = null

    private fun registerBadgeLifecycle() {
        if (lifecycleCallbacks != null) return
        val cb = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(activity: Activity) {
                if (!activity.javaClass.name.startsWith("com.tencent.mm.plugin.sns.ui.")) return
                val root = runCatching { activity.window.decorView }.getOrNull() ?: return
                currentRoot = root
                if (preDrawListeners.containsKey(root)) return
                val listener = ViewTreeObserver.OnPreDrawListener {
                    sweepBadges()
                    true
                }
                preDrawListeners[root] = listener
                runCatching { root.viewTreeObserver.addOnPreDrawListener(listener) }
            }

            override fun onActivityPaused(activity: Activity) {
                val root = runCatching { activity.window.decorView }.getOrNull() ?: return
                preDrawListeners.remove(root)?.let { l ->
                    runCatching { root.viewTreeObserver.removeOnPreDrawListener(l) }
                }
                if (currentRoot === root) currentRoot = null
            }

            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        }
        lifecycleCallbacks = cb
        runCatching { HostInfo.application.registerActivityLifecycleCallbacks(cb) }
            .onFailure { WeLogger.w(TAG, "角标生命周期注册失败", it) }
    }

    private fun unregisterBadgeLifecycle() {
        lifecycleCallbacks?.let { cb ->
            runCatching { HostInfo.application.unregisterActivityLifecycleCallbacks(cb) }
        }
        lifecycleCallbacks = null
        preDrawListeners.forEach { (root, l) ->
            runCatching { root.viewTreeObserver.removeOnPreDrawListener(l) }
        }
        preDrawListeners.clear()
        attachedBadges.forEach { (v, d) -> runCatching { v.overlay.remove(d) } }
        attachedBadges.clear()
        currentRoot = null
    }

    private fun sweepBadges() {
        val now = System.currentTimeMillis()
        if (now - lastSweepAt < 500) return
        lastSweepAt = now
        val root = currentRoot ?: return
        // 启动时登录态可能还没就绪，onEnable 里加载不到保留标记；这里按账号懒加载一次。
        val selfNow = WeApi.selfWxId
        if (selfNow.isNotEmpty() && retainedLoadedFor != selfNow) {
            retainedLoadedFor = selfNow
            loadRetained()
        }
        runCatching {
            val candidates = HashMap<Long, View>()
            var nodes = 0
            fun walk(v: View, depth: Int) {
                if (depth > 24 || nodes > 1200) return
                nodes++
                val tag = runCatching { v.tag }.getOrNull()
                if (tag != null) {
                    val snsId = snsIdFromTag(tag)
                    if (snsId != null && snsId != 0L && isRetained(snsId) && v.width > 0 && v.height > 0) {
                        val prev = candidates[snsId]
                        if (prev == null || v.width.toLong() * v.height > prev.width.toLong() * prev.height) {
                            candidates[snsId] = v
                        }
                    }
                }
                if (v is ViewGroup) {
                    for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
                }
            }
            walk(root, 0)
            val targets = candidates.values.toSet()
            for (v in targets) {
                if (!attachedBadges.containsKey(v)) {
                    val d = InterceptBadge(v.context)
                    runCatching {
                        v.overlay.add(d)
                        attachedBadges[v] = d
                    }
                }
            }
            val it = attachedBadges.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (e.key !in targets) {
                    runCatching { e.key.overlay.remove(e.value) }
                    it.remove()
                }
            }
        }.onFailure { WeLogger.w(TAG, "角标刷新异常", it) }
    }

    /** view.tag 可能是 SnsInfo 本身，也可能是包了一层的微信对象（与上下文菜单的解析方式一致）。 */
    private fun snsIdFromTag(tag: Any): Long? {
        val info = if (tag.javaClass.name == SNS_INFO_CLASS) tag else findSnsInfoInFields(tag)
        if (info == null) return null
        return readLongField(info, "field_snsId")
    }

    private fun findSnsInfoInFields(obj: Any): Any? {
        if (!obj.javaClass.name.startsWith("com.tencent.mm.")) return null
        var c: Class<*>? = obj.javaClass
        while (c != null && c != Any::class.java) {
            for (f in c.declaredFields) {
                if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                if (f.type.name == SNS_INFO_CLASS) {
                    return runCatching {
                        f.isAccessible = true
                        f.get(obj)
                    }.getOrNull()
                }
            }
            c = c.superclass
        }
        return null
    }

    private fun readLongField(obj: Any, name: String): Long? {
        var c: Class<*>? = obj.javaClass
        while (c != null && c != Any::class.java) {
            val found = runCatching {
                val f = c!!.getDeclaredField(name)
                f.isAccessible = true
                f.getLong(obj)
            }.getOrNull()
            if (found != null) return found
            c = c.superclass
        }
        return null
    }

    // ── update 路径水印（软删除/来源移除场景，保留原逻辑） ─────────────────────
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