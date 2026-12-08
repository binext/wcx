package com.Johnny.wcx.features.items.chat

import android.app.Activity
import android.content.ContextWrapper
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.util.TypedValue
import com.Johnny.wcx.features.core.Feature
import com.Johnny.wcx.features.core.SwitchFeature
import com.Johnny.wcx.utils.WeLogger
import com.tencent.mm.pluginsdk.ui.chat.ChattingUILayout
import dev.ujhhgtg.reflekt.reflekt

@Feature(
    name = "聊天页沉浸式透明状态栏",
    categories = ["聊天"],
    description = "聊天界面状态栏全透明，聊天背景向上延伸填充状态栏区域"
)
@Suppress("DEPRECATION")
object ImmersiveStatusBar : SwitchFeature() {
    override val defaultEnabled: Boolean = false

    private const val TAG = "ImmersiveStatusBar"
    private data class ChatWindow(
        val layout: ChattingUILayout,
        val color: Int,
        val contrast: Boolean?,
        val backdrop: StatusBarBackdrop,
        var geometry: String? = null,
    )

    // 只在状态栏区域绘制聊天背景。聊天页与列表共用窗口，切换全屏
    // 布局标志会在返回途中重新分发 inset，让列表标题栏跳动。
    private class StatusBarBackdrop(private val background: Drawable) : Drawable() {
        override fun draw(canvas: Canvas) {
            val save = canvas.save()
            canvas.clipRect(bounds)
            background.draw(canvas)
            canvas.restoreToCount(save)
        }

        override fun setAlpha(alpha: Int) { background.alpha = alpha }
        override fun setColorFilter(colorFilter: ColorFilter?) { background.colorFilter = colorFilter }
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

        fun update(decor: View, height: Int) {
            if (bounds.width() == decor.width && bounds.height() == height &&
                background.bounds.height() == decor.height
            ) return
            background.setBounds(0, 0, decor.width, decor.height)
            setBounds(0, 0, decor.width, height)
            invalidateSelf()
        }
    }

    private val activeChats = mutableMapOf<Activity, ChatWindow>()
    private val listeners = mutableMapOf<ChattingUILayout, ViewTreeObserver.OnGlobalLayoutListener>()

    override fun onEnable() {
        ChattingUILayout::class.reflekt().firstMethod {
            name = "onLayout"
            superclass()
        }.hookAfter {
            val layout = thisObject as? ChattingUILayout ?: return@hookAfter
            if (!layout.isAttachedToWindow || layout in listeners) return@hookAfter
            val activity = generateSequence(layout.context) { (it as? ContextWrapper)?.baseContext }
                .filterIsInstance<Activity>().firstOrNull() ?: return@hookAfter
            val listener = ViewTreeObserver.OnGlobalLayoutListener { update(activity, layout) }
            listeners[layout] = listener
            layout.viewTreeObserver.addOnGlobalLayoutListener(listener)
            layout.addOnAttachStateChangeListener(detachListener)
            update(activity, layout)
        }
    }

    private fun update(activity: Activity, layout: ChattingUILayout) {
        val current = activeChats[activity]
        if (!layout.isShown || layout.width == 0 || layout.height == 0) {
            if (current?.layout === layout) restore(activity)
            return
        }
        val window = activity.window
        val decor = window.decorView
        val insets = decor.rootWindowInsets ?: return
        val statusTop = if (Build.VERSION.SDK_INT >= 30) {
            insets.getInsets(WindowInsets.Type.statusBars()).top
        } else {
            insets.systemWindowInsetTop
        }
        if (statusTop == 0) {
            if (current?.layout === layout) restore(activity)
            return
        }
        val state = current?.takeIf { it.layout === layout } ?: run {
            restore(activity)
            val backdrop = StatusBarBackdrop(chatBackground(layout))
            backdrop.update(decor, statusTop)
            val next = ChatWindow(
                layout, window.statusBarColor,
                if (Build.VERSION.SDK_INT >= 29) window.isStatusBarContrastEnforced else null,
                backdrop,
            )
            activeChats[activity] = next
            decor.overlay.add(backdrop)
            WeLogger.i(TAG, "已应用聊天页状态栏背景: ${activity.javaClass.simpleName}")
            // 诊断：确认 backdrop 真的挂上了 overlay、尺寸是否覆盖状态栏条带。
            WeLogger.i(
                TAG,
                "状态栏背景挂载 decor=${decor.width}x${decor.height} statusTop=$statusTop " +
                    "backdrop=${backdrop.bounds.width()}x${backdrop.bounds.height()} " +
                    "overlay=${decor.overlay.javaClass.simpleName}"
            )
            next
        }
        val geometry = describeGeometry(activity, layout, statusTop)
        if (state.geometry != geometry) {
            state.geometry = geometry
            WeLogger.i(TAG, "聊天状态栏布局 ${activity.javaClass.simpleName} $geometry")
        }
        state.backdrop.update(decor, statusTop)
        if (window.statusBarColor != Color.TRANSPARENT) window.statusBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29 && window.isStatusBarContrastEnforced) {
            window.isStatusBarContrastEnforced = false
        }
    }

    // 记录宿主消费顶部 inset 的位置，区分聊天布局、共享内容根和窗口装饰。
    private fun describeGeometry(activity: Activity, layout: ChattingUILayout, statusTop: Int): String {
        fun describe(view: View?): String {
            if (view == null) return "-"
            val location = IntArray(2)
            view.getLocationInWindow(location)
            return "${view.javaClass.simpleName}(y=${location[1]},padding=${view.paddingTop}," +
                "fits=${view.fitsSystemWindows},shown=${view.isShown})"
        }
        val decor = activity.window.decorView
        val root = decor.findViewById<View>(android.R.id.content)
        return "statusTop=$statusTop ui=${decor.systemUiVisibility.toString(16)} " +
            "root=${describe(root)} parent=${describe(layout.parent as? View)} chat=${describe(layout)}"
    }

    private fun chatBackground(layout: ChattingUILayout): Drawable {
        // 复制背景，避免状态栏绘制调整微信原图的 bounds。
        val own = layout.background
        val parent = (layout.parent as? View)?.background
        // 诊断：状态栏画不出聊天背景时，先确认取到的到底是原图、父布局背景还是主题纯色。
        WeLogger.i(
            TAG,
            "状态栏背景来源=${if (own != null) "chat" else if (parent != null) "parent" else "theme"} " +
                "own=${describeDrawable(own)} parent=${describeDrawable(parent)}"
        )
        val background = own ?: parent
        background?.constantState?.newDrawable(layout.resources, layout.context.theme)?.let {
            WeLogger.i(TAG, "状态栏背景副本=${describeDrawable(it)}")
            return it.mutate()
        }
        val value = TypedValue()
        val color = if (layout.context.theme.resolveAttribute(android.R.attr.colorBackground, value, true) &&
            value.type in TypedValue.TYPE_FIRST_COLOR_INT..TypedValue.TYPE_LAST_COLOR_INT
        ) value.data else Color.BLACK
        WeLogger.i(TAG, "状态栏背景回退主题色 color=#%08x".format(color))
        return ColorDrawable(color)
    }

    private fun describeDrawable(drawable: Drawable?): String {
        if (drawable == null) return "-"
        val color = (drawable as? ColorDrawable)?.color?.let { "#%08x".format(it) } ?: "-"
        return "${drawable.javaClass.simpleName}(color=$color,state=${drawable.constantState?.javaClass?.simpleName},${drawable.bounds.width()}x${drawable.bounds.height()})"
    }

    private fun restore(activity: Activity) {
        val state = activeChats.remove(activity) ?: return
        val window = activity.window
        window.decorView.overlay.remove(state.backdrop)
        window.statusBarColor = state.color
        if (Build.VERSION.SDK_INT >= 29 && state.contrast != null) {
            window.isStatusBarContrastEnforced = state.contrast
        }
        WeLogger.i(TAG, "已恢复聊天页状态栏: ${activity.javaClass.simpleName}")
        val decor = window.decorView
        decor.post {
            if (activity !in activeChats && decor.isAttachedToWindow) {
                val insets = decor.rootWindowInsets ?: return@post
                val top = if (Build.VERSION.SDK_INT >= 30) {
                    insets.getInsets(WindowInsets.Type.statusBars()).top
                } else {
                    insets.systemWindowInsetTop
                }
                WeLogger.i(TAG, "退出聊天布局 ${activity.javaClass.simpleName} ${describeGeometry(activity, state.layout, top)}")
            }
        }
    }

    private val detachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) = Unit

        override fun onViewDetachedFromWindow(v: View) {
            val layout = v as? ChattingUILayout ?: return
            unobserve(layout)
            activeChats.entries.firstOrNull { it.value.layout === layout }?.key?.let(::restore)
        }
    }

    private fun unobserve(layout: ChattingUILayout) {
        val listener = listeners.remove(layout) ?: return
        if (layout.viewTreeObserver.isAlive) layout.viewTreeObserver.removeOnGlobalLayoutListener(listener)
        layout.removeOnAttachStateChangeListener(detachListener)
    }

    override fun onDisable() {
        listeners.keys.toList().forEach(::unobserve)
        activeChats.keys.toList().forEach(::restore)
    }
}
