package com.Johnny.wcx.features.items.chat

import android.app.Activity
import android.content.ContextWrapper
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.widget.ImageView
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
    // 8.0.80 ChattingBackgroundComponent 的壁纸 ImageView 及默认底色。
    private const val CHAT_WALLPAPER_ID = 0x7f0a0f6d
    private const val CHAT_BACKGROUND_COLOR = 0x7f06042d

    private data class ChatWindow(
        val layout: ChattingUILayout,
        val color: Int,
        val contrast: Boolean?,
        val addedLayoutFullscreen: Boolean,
        val strip: ChatStatusStrip?,
    )

    private class ChatStatusStrip(private val layout: ChattingUILayout) : Drawable() {
        private var logged = false

        override fun draw(canvas: Canvas) {
            val background = layout.background?.takeUnless {
                it is ColorDrawable && Color.alpha(it.color) == 0
            }
            val wallpaper = generateSequence<View>(layout) { it.parent as? View }
                .firstNotNullOfOrNull { view ->
                    (view.findViewById<View>(CHAT_WALLPAPER_ID) as? ImageView)
                        ?.takeIf { it.isShown && it.width > 0 && it.drawable != null }
                }
            val save = canvas.save()
            canvas.clipRect(bounds)
            canvas.drawColor(layout.context.getColor(CHAT_BACKGROUND_COLOR))
            if (background != null && !background.bounds.isEmpty) background.draw(canvas)
            wallpaper?.draw(canvas)
            canvas.restoreToCount(save)
            if (!logged) {
                logged = true
                val drawable = wallpaper?.drawable ?: background
                WeLogger.i(TAG, "聊天状态栏已绘制聊天背景 inset=${bounds.height()} drawable=${drawable?.javaClass?.simpleName}")
            }
        }

        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(colorFilter: ColorFilter?) = Unit
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private data class FolderWindow(val root: View, val originalTop: Int, val appliedTop: Int)
    private val folderWindows = mutableMapOf<Activity, FolderWindow>()

    private val activeChats = mutableMapOf<Activity, ChatWindow>()
    private val listeners = mutableMapOf<ChattingUILayout, ViewTreeObserver.OnGlobalLayoutListener>()

    override fun onEnable() {
        if (HostInfo.versionCode == 3220L) {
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
        val state = if (current != null && current.layout === layout) {
            current
        } else {
            restore(activity)
            val layoutFullscreen = View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            val flags = decor.systemUiVisibility
            val addedLayoutFullscreen = allowWindowLayoutChange && flags and layoutFullscreen == 0
            val strip = if (HostInfo.versionCode == 3220L) ChatStatusStrip(layout) else null
            val chat = ChatWindow(
                layout, window.statusBarColor,
                if (Build.VERSION.SDK_INT >= 29) window.isStatusBarContrastEnforced else null,
                addedLayoutFullscreen,
                strip,
            )
            activeChats[activity] = chat
            // 在宿主子视图之上绘制聊天背景，上方的系统状态栏保持透明。
            strip?.let { decor.overlay.add(it) }
            if (addedLayoutFullscreen) decor.systemUiVisibility = flags or layoutFullscreen
            WeLogger.i(TAG, "已应用聊天页沉浸布局: ${activity.javaClass.simpleName} inset=$statusTop")
            chat
        }
        state.strip?.let {
            if (it.bounds.width() != decor.width || it.bounds.height() != statusTop) {
                it.setBounds(0, 0, decor.width, statusTop)
                it.invalidateSelf()
            }
        }
        if (window.statusBarColor != Color.TRANSPARENT) window.statusBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29 && window.isStatusBarContrastEnforced) {
            window.isStatusBarContrastEnforced = false
        }
    }

    private fun restore(activity: Activity) {
        val state = activeChats.remove(activity) ?: return
        val window = activity.window
        state.strip?.let { window.decorView.overlay.remove(it) }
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
