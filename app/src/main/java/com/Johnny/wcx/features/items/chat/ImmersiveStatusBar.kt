package com.Johnny.wcx.features.items.chat

import android.app.Activity
import android.content.ContextWrapper
import android.graphics.Color
import android.os.Build
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowInsets
import androidx.core.view.WindowCompat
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
    private val layoutFlag = View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN

    private data class ChatWindow(
        val layout: ChattingUILayout,
        val color: Int,
        val contrast: Boolean?,
        val lightIcons: Boolean,
        val fullscreenFlag: Int,
        val padding: Int,
        var appliedPadding: Int? = null,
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
        if (current?.layout !== layout) {
            restore(activity)
            val window = activity.window
            val decor = window.decorView
            val controller = WindowCompat.getInsetsController(window, decor)
            activeChats[activity] = ChatWindow(
                layout, window.statusBarColor,
                if (Build.VERSION.SDK_INT >= 29) window.isStatusBarContrastEnforced else null,
                controller.isAppearanceLightStatusBars, decor.systemUiVisibility and layoutFlag,
                layout.paddingTop,
            )
            decor.systemUiVisibility = decor.systemUiVisibility or layoutFlag
            window.statusBarColor = Color.TRANSPARENT
            if (Build.VERSION.SDK_INT >= 29) window.isStatusBarContrastEnforced = false
            controller.isAppearanceLightStatusBars = false
            WeLogger.i(TAG, "已应用聊天页沉浸状态栏: ${activity.javaClass.simpleName}")
        }
        val state = activeChats[activity] ?: return
        val insets = layout.rootWindowInsets ?: return
        val statusTop = if (Build.VERSION.SDK_INT >= 30) {
            insets.getInsets(WindowInsets.Type.statusBars()).top
        } else {
            insets.systemWindowInsetTop
        }
        val position = IntArray(2)
        layout.getLocationInWindow(position)
        val top = maxOf(state.padding, statusTop - position[1])
        if (layout.paddingTop != top) {
            state.appliedPadding = top
            layout.setPadding(layout.paddingLeft, top, layout.paddingRight, layout.paddingBottom)
        }
    }

    private fun restore(activity: Activity) {
        val state = activeChats.remove(activity) ?: return
        val window = activity.window
        val decor = window.decorView
        decor.systemUiVisibility = (decor.systemUiVisibility and layoutFlag.inv()) or state.fullscreenFlag
        window.statusBarColor = state.color
        if (Build.VERSION.SDK_INT >= 29 && state.contrast != null) {
            window.isStatusBarContrastEnforced = state.contrast
        }
        WindowCompat.getInsetsController(window, decor).isAppearanceLightStatusBars = state.lightIcons
        val layout = state.layout
        if (layout.paddingTop == state.appliedPadding) {
            layout.setPadding(layout.paddingLeft, state.padding, layout.paddingRight, layout.paddingBottom)
        }
        WeLogger.i(TAG, "已恢复聊天页状态栏: ${activity.javaClass.simpleName}")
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
