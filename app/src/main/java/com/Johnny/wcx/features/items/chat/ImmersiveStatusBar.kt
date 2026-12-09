package com.Johnny.wcx.features.items.chat

import android.app.Activity
import android.content.ContextWrapper
import android.graphics.Color
import android.os.Build
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowInsets
import com.Johnny.wcx.features.core.Feature
import com.Johnny.wcx.features.core.SwitchFeature
import com.Johnny.wcx.utils.WeLogger
import com.tencent.mm.pluginsdk.ui.chat.ChattingUILayout
import com.tencent.mm.ui.conversation.ConvBoxServiceConversationUI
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
        val addedLayoutFullscreen: Boolean,
    )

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
            val isFolder = activity is ConvBoxServiceConversationUI
            var wasVisible = false
            val listener = ViewTreeObserver.OnGlobalLayoutListener {
                val visible = layout.isShown && layout.width > 0 && layout.height > 0
                if (visible != wasVisible) {
                    wasVisible = visible
                    logChatInsets(activity, layout, if (visible) "聊天显示" else "聊天退出")
                }
                // 归拢列表与聊天共用窗口。记录几何位置，保留宿主窗口布局。
                if (!isFolder) update(activity, layout)
            }
            listeners[layout] = listener
            layout.viewTreeObserver.addOnGlobalLayoutListener(listener)
            layout.addOnAttachStateChangeListener(detachListener)
            listener.onGlobalLayout()
        }
    }

    private fun logChatInsets(activity: Activity, layout: ChattingUILayout, phase: String) {
        val decor = activity.window.decorView
        val insets = decor.rootWindowInsets
        val statusTop = if (Build.VERSION.SDK_INT >= 30) {
            insets?.getInsets(WindowInsets.Type.statusBars())?.top
        } else {
            insets?.systemWindowInsetTop
        }
        fun top(view: View?): Int? = view?.let {
            val location = IntArray(2)
            it.getLocationOnScreen(location)
            location[1]
        }
        val root = decor.findViewById<View>(android.R.id.content)
        val visibleChildTop = (root as? android.view.ViewGroup)?.let { group ->
            (0 until group.childCount).firstNotNullOfOrNull { index ->
                top(group.getChildAt(index).takeIf { it.isShown })
            }
        }
        WeLogger.i(TAG, "$phase ${activity.javaClass.simpleName} inset=$statusTop " +
            "rootY=${top(root)} visibleChildY=$visibleChildTop chatY=${top(layout)} chatPadding=${layout.paddingTop} " +
            "ui=${decor.systemUiVisibility.toString(16)}")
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
        if (current?.layout !== layout) {
            restore(activity)
            val layoutFullscreen = View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            val flags = decor.systemUiVisibility
            val addedLayoutFullscreen = flags and layoutFullscreen == 0
            activeChats[activity] = ChatWindow(
                layout, window.statusBarColor,
                if (Build.VERSION.SDK_INT >= 29) window.isStatusBarContrastEnforced else null,
                addedLayoutFullscreen,
            )
            // 实际聊天背景进入状态栏区域，沿用宿主顶部 padding 保护聊天控件。
            if (addedLayoutFullscreen) decor.systemUiVisibility = flags or layoutFullscreen
            WeLogger.i(TAG, "已应用聊天页沉浸布局: ${activity.javaClass.simpleName} inset=$statusTop")
        }
        if (window.statusBarColor != Color.TRANSPARENT) window.statusBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29 && window.isStatusBarContrastEnforced) {
            window.isStatusBarContrastEnforced = false
        }
    }

    private fun restore(activity: Activity) {
        val state = activeChats.remove(activity) ?: return
        val window = activity.window
        if (state.addedLayoutFullscreen) {
            val decor = window.decorView
            decor.systemUiVisibility = decor.systemUiVisibility and View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN.inv()
        }
        window.statusBarColor = state.color
        if (Build.VERSION.SDK_INT >= 29 && state.contrast != null) {
            window.isStatusBarContrastEnforced = state.contrast
        }
        WeLogger.i(TAG, "已恢复聊天页状态栏: ${activity.javaClass.simpleName}")
    }

    private val detachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) = Unit

        override fun onViewDetachedFromWindow(v: View) {
            val layout = v as? ChattingUILayout ?: return
            if (layout !in listeners) return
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
