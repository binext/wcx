package com.Johnny.wcx.features.items.moments

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.Johnny.wcx.features.api.core.WeApi
import com.Johnny.wcx.features.api.ui.MomentsNotifyApi
import com.Johnny.wcx.features.api.ui.WeMomentsApi
import com.Johnny.wcx.features.core.ClickableFeature
import com.Johnny.wcx.features.core.Feature
import com.Johnny.wcx.preferences.WePrefs.Companion.prefOption
import com.Johnny.wcx.ui.content.AlertDialogContent
import com.Johnny.wcx.ui.content.Button
import com.Johnny.wcx.ui.content.m3.SwitchWidget
import com.Johnny.wcx.ui.utils.showComposeDialog
import com.Johnny.wcx.utils.WeLogger
import de.robv.android.xposed.XC_MethodHook
import java.util.WeakHashMap
import kotlin.math.ceil

/**
 * 朋友圈防撤回（v2.0 通知层路线，RT 同构）。
 *
 * hook f3.R 删除通知处理：别人删的动态命中即吞通知，本地删库/UPDATE 隐藏/UI 移除都不发生，
 * 行原样留在库里，刷新后仍在。自己删默认放行（与 RT 一致）；开关开启时连自己的删除通知也吞，
 * 当前列表会即时移除（微信 UI 行为），刷新后动态回来。
 *
 * 徽标：hook 时间线适配器 getView，绑定即按 view.tag(localId)→SnsInfo→保留集合 挂红胶囊 Overlay，
 * 无事后扫描、无延迟。不改任何 DB 内容。
 */
@Feature(name = "朋友圈防撤回", categories = ["朋友圈"], description = "拦截他人朋友圈删除通知并挂「已拦截」角标")
object AntiMomentsDelete : ClickableFeature() {

    private const val TAG = "AntiMomentsDelete"
    const val INTERCEPT_MARKER = "[拦截删除]"

    /** 防删除自己的朋友圈：默认关（自己删除正常放行，与 RT 行为一致）。 */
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
                        description = "开启后自己删除的朋友圈也会被拦截保留（当前列表即时移除，刷新后回来）；关闭时自己删除正常放行",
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

    override fun onEnable() {
        MomentsNotifyApi.ensureLoaded()
        val deleteMethods = MomentsNotifyApi.deleteNotifyMethods
        if (deleteMethods.isEmpty()) {
            WeLogger.e(TAG, "f3.L/R 删除通知入口未解析（需微信 8.0.80/3220），朋友圈防撤回不生效")
        } else {
            deleteMethods.forEach { m ->
                m.hookBefore {
                    if (!isActive) return@hookBefore
                    val pi6 = args.getOrNull(1) ?: return@hookBefore
                    if (MomentsNotifyApi.notifyType(pi6) != MomentsNotifyApi.NOTIFY_TYPE_MOMENT_DELETE) return@hookBefore
                    handleMomentDeleteNotify(this)
                }
            }
            WeLogger.i(TAG, "enabled: 删除通知层拦截已挂 ${deleteMethods.map { it.name }}, antiDeleteSelf=$antiDeleteSelf")
        }
        val getView = MomentsNotifyApi.adapterGetView
        if (getView == null) {
            WeLogger.w(TAG, "适配器 getView 未解析，角标不生效")
        } else {
            getView.hookAfter {
                if (!isActive) return@hookAfter
                val itemView = result as? View ?: return@hookAfter
                runCatching { attachBadges(itemView, 0) }
                    .onFailure { WeLogger.w(TAG, "角标挂载异常", it) }
            }
            WeLogger.i(TAG, "enabled: getView 渲染层角标已挂")
        }
    }

    /**
     * f3.R(qi6, pi6, long snsId, long, String, n3) → boolean。
     * args[1]=通知对象 pi6（h=类型, d=发起者），args[2]=snsId。
     * 判定链与 RT case6 同构：账号可用 → 行存在且有效 → sourceType≠0 → h==11 →
     * 发起者==作者 → 归属判断（自己删默认放行）→ 别人删时避开 UI 本地删除队列 → 账号未切换 → 吞通知。
     */
    private fun handleMomentDeleteNotify(param: XC_MethodHook.MethodHookParam) {
        try {
            val self = WeApi.selfWxId
            if (self.isEmpty()) return
            val pi6 = param.args.getOrNull(1) ?: return
            val snsId = param.args.getOrNull(2) as? Long ?: return
            if (MomentsNotifyApi.notifyType(pi6) != MomentsNotifyApi.NOTIFY_TYPE_MOMENT_DELETE) return
            val info = WeMomentsApi.getSnsInfoBySnsId(snsId) ?: return
            if (!MomentsNotifyApi.snsValid(info)) return
            if (MomentsNotifyApi.snsSourceType(info) == 0) return
            val owner = MomentsNotifyApi.snsOwner(info) ?: return
            val initiator = MomentsNotifyApi.notifyInitiator(pi6)
            if (initiator != owner) return
            val isSelf = owner == self
            if (isSelf && !antiDeleteSelf) {
                WeLogger.i(TAG, "allow moment delete（自己的朋友圈，开关关）: sns=$snsId")
                return
            }
            // 别人删：避开微信 UI 正在执行的本地删除（批量清理等）。自己删+开关开时跳过此检查。
            if (!isSelf && MomentsNotifyApi.uiDeleteQueueContains(snsId)) {
                WeLogger.i(TAG, "allow moment delete（UI 本地删除队列）: sns=$snsId")
                return
            }
            if (WeApi.selfWxId != self) {
                WeLogger.w(TAG, "SNS账号在删除通知期间改变，放行: sns=$snsId")
                return
            }
            MomentsNotifyApi.retainMoment(snsId)
            WeLogger.i(TAG, "blocked moment delete notify: sns=$snsId owner=$owner self=$self")
            param.result = true
        } catch (t: Throwable) {
            WeLogger.e(TAG, "删除通知处理异常", t)
        }
    }

    // ── 角标：胶囊「已拦截」，红系配色、完全不透明，不调暗内容（RT q1.l 同构）──
    private class InterceptBadge(context: Context) : Drawable(), View.OnLayoutChangeListener {
        private val density = context.resources.displayMetrics.density
        private val dark = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (dark) 0xFFEF9A9A.toInt() else 0xFFC62828.toInt()
            textSize = context.resources.configuration.fontScale.coerceIn(1f, 1.3f) * 10f * density
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = if (dark) 0xFF3E1C1C.toInt() else 0xFFFFCDD2.toInt()
        }
        private val fm = textPaint.fontMetrics
        private val w = ceil(12f * density + textPaint.measureText(TEXT))
        private val h = ceil(4f * density + (fm.descent - fm.ascent))
        private var host: View? = null

        fun attach(v: View) {
            host = v
            setBounds(0, 0, v.width, v.height)
            v.overlay.add(this)
            v.addOnLayoutChangeListener(this)
            val desc = v.contentDescription?.toString().orEmpty()
            if (desc.isNotEmpty() && !desc.contains(TEXT)) v.contentDescription = "$desc，$TEXT"
        }

        fun detach() {
            host?.let { v ->
                runCatching { v.overlay.remove(this) }
                runCatching { v.removeOnLayoutChangeListener(this) }
            }
            host = null
        }

        override fun onLayoutChange(v: View, l: Int, t: Int, r: Int, b: Int, ol: Int, ot: Int, or: Int, ob: Int) {
            setBounds(0, 0, v.width, v.height)
            v.invalidate()
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            val right = b.right - 4f * density
            val top = b.top + 4f * density
            val rect = RectF(right - w, top, right, top + h)
            canvas.drawRoundRect(rect, h / 2f, h / 2f, bgPaint)
            canvas.drawText(TEXT, rect.left + 6f * density, rect.top + 2f * density - fm.ascent, textPaint)
        }

        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

        companion object {
            private const val TEXT = "已拦截"
        }
    }

    /** view → 挂标时的 snsId 与 Drawable。每次绑定先摘旧标再按当前数据重挂（RT 同构）。 */
    private val attached = WeakHashMap<View, Pair<Long, InterceptBadge>>()

    private fun attachBadges(v: View, depth: Int) {
        if (depth > 24) return
        attached.remove(v)?.second?.detach()
        if (v.visibility == View.VISIBLE) {
            val info = MomentsNotifyApi.snsInfoFromTag(v.tag)
            if (info != null) {
                // tag 命中即停（RT：找到带 localId 的节点就不再下钻）
                if (MomentsNotifyApi.snsValid(info)) {
                    val snsId = MomentsNotifyApi.snsId(info)
                    if (snsId != 0L && MomentsNotifyApi.isMomentRetained(snsId)) {
                        val d = InterceptBadge(v.context)
                        runCatching {
                            d.attach(v)
                            attached[v] = snsId to d
                            WeLogger.d(TAG, "角标已挂: sns=$snsId view=${v.javaClass.simpleName}")
                        }.onFailure { d.detach() }
                    }
                }
                return
            }
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) attachBadges(v.getChildAt(i), depth + 1)
        }
    }
}