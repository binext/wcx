package com.Johnny.wcx.features.items.chat

import android.app.Activity
import android.content.ContextWrapper
import android.graphics.Canvas
import android.graphics.Color
import android.os.Build
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowInsets
import com.Johnny.wcx.features.core.Feature
import com.Johnny.wcx.features.core.SwitchFeature
import com.Johnny.wcx.utils.WeLogger
import com.Johnny.wcx.utils.HostInfo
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
        var hostStripSuppressed: Boolean = false,
    )

    private data class FolderWindow(val root: View, val originalTop: Int, val appliedTop: Int)
    private val folderWindows = mutableMapOf<Activity, FolderWindow>()

    private val activeChats = mutableMapOf<Activity, ChatWindow>()
    private val listeners = mutableMapOf<ChattingUILayout, ViewTreeObserver.OnGlobalLayoutListener>()

    override fun onEnable() {
        if (HostInfo.versionCode == 3220L) {
            hookHostStatusBarDrawing()
            ConvBoxServiceConversationUI::class.reflekt().firstMethodOrNull {
                name = "onDestroy"
                parameters()
                superclass()
            }?.hookBefore {
                val activity = thisObject as? ConvBoxServiceConversationUI ?: return@hookBefore
                restoreFolderWindow(activity)
            }
        }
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
                if (isFolder && visible && HostInfo.versionCode == 3220L) prepareFolderWindow(activity)
                if (!isFolder || contentReachesTop(activity)) update(activity, layout, allowWindowLayoutChange = !isFolder)
                else if (activeChats[activity]?.layout === layout) restore(activity)
            }
            listeners[layout] = listener
            layout.viewTreeObserver.addOnGlobalLayoutListener(listener)
            layout.addOnAttachStateChangeListener(detachListener)
            listener.onGlobalLayout()
        }
    }

    private fun prepareFolderWindow(activity: Activity) {
        val decor = activity.window.decorView
        val fullscreen = View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
        if (activity in folderWindows || decor.systemUiVisibility and fullscreen != 0) return
        val root = decor.findViewById<View>(android.R.id.content) ?: return
        val position = IntArray(2)
        root.getLocationInWindow(position)
        val inset = decor.rootWindowInsets?.let {
            if (Build.VERSION.SDK_INT >= 30) it.getInsets(WindowInsets.Type.statusBars()).top
            else it.systemWindowInsetTop
        } ?: return
        if (inset <= 0 || position[1] != inset) return
        val originalTop = root.paddingTop
        val appliedTop = originalTop + inset
        folderWindows[activity] = FolderWindow(root, originalTop, appliedTop)
        // 窗口只切一次。根内容用等量 padding 保持列表几何，聊天退出时只恢复颜色。
        root.setPadding(root.paddingLeft, appliedTop, root.paddingRight, root.paddingBottom)
        decor.systemUiVisibility = decor.systemUiVisibility or fullscreen
        WeLogger.i(TAG, "归拢沉浸窗口固定顶部补偿 inset=$inset rootPadding=$appliedTop")
    }

    private fun restoreFolderWindow(activity: Activity) {
        restore(activity)
        val state = folderWindows.remove(activity) ?: return
        val root = state.root
        if (root.paddingTop == state.appliedTop) {
            root.setPadding(root.paddingLeft, state.originalTop, root.paddingRight, root.paddingBottom)
        }
        val decor = activity.window.decorView
        decor.systemUiVisibility = decor.systemUiVisibility and View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN.inv()
    }

    private fun contentReachesTop(activity: Activity): Boolean {
        val content = activity.window.decorView.findViewById<View>(android.R.id.content) ?: return false
        val position = IntArray(2)
        content.getLocationInWindow(position)
        return position[1] == 0
    }

    private fun hookHostStatusBarDrawing() {
        val hostClass = runCatching {
            Class.forName("com.tencent.mm.ui.statusbar.DrawStatusBarFrameLayout", false,
                ChattingUILayout::class.java.classLoader)
        }.getOrNull() ?: return
        val draw = hostClass.reflekt().firstMethodOrNull {
            name = "dispatchDraw"
            parameters(Canvas::class)
        } ?: return
        val beforeColor = hostClass.reflekt().firstFieldOrNull { name = "i"; type = Int::class }
            ?.self?.apply { isAccessible = true } ?: return
        val afterColor = hostClass.reflekt().firstFieldOrNull { name = "m"; type = Int::class }
            ?.self?.apply { isAccessible = true } ?: return
        val colorsKey = "wcx.immersive.statusBarPaintColors"
        draw.hookBefore {
            val view = thisObject as? View ?: return@hookBefore
            val chat = activeChats.entries.firstOrNull { (activity, state) ->
                view.rootView === activity.window.decorView && state.layout.isShown &&
                    generateSequence<View>(state.layout) { it.parent as? View }.any { it === view }
            }?.value ?: return@hookBefore
            if (!chat.hostStripSuppressed) {
                chat.hostStripSuppressed = true
                WeLogger.i(TAG, "聊天宿主顶部色块绘制已处理: ${view.javaClass.simpleName}")
            }
            // 8.0.80 可以在子视图绘制前或后用宿主色块盖住状态栏区域。
            setObjectExtra(colorsKey, intArrayOf(beforeColor.getInt(view), afterColor.getInt(view)))
            beforeColor.setInt(view, Color.TRANSPARENT)
            afterColor.setInt(view, Color.TRANSPARENT)
        }
        draw.hookAfter {
            val colors = getObjectExtra(colorsKey) as? IntArray ?: return@hookAfter
            beforeColor.setInt(thisObject, colors[0])
            afterColor.setInt(thisObject, colors[1])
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

    private fun update(activity: Activity, layout: ChattingUILayout, allowWindowLayoutChange: Boolean) {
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
            val addedLayoutFullscreen = allowWindowLayoutChange && flags and layoutFullscreen == 0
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
        folderWindows.keys.toList().forEach(::restoreFolderWindow)
        activeChats.keys.toList().forEach(::restore)
    }
}
