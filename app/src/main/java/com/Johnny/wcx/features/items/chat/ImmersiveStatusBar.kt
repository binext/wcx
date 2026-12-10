package com.Johnny.wcx.features.items.chat

import android.app.Activity
import android.content.ContextWrapper
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.widget.ImageView
import com.Johnny.wcx.utils.android.runOnUiThread
import com.Johnny.wcx.features.core.Feature
import com.Johnny.wcx.features.core.SwitchFeature
import com.Johnny.wcx.utils.WeLogger
import com.Johnny.wcx.utils.HostInfo
import com.tencent.mm.pluginsdk.ui.chat.ChattingUILayout
import com.tencent.mm.ui.chatting.ChattingUI
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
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
    private const val CHAT_WALLPAPER_ID = 0x7f0a0f6d
    private const val HOST_STATUS_LAYOUT = "com.tencent.mm.ui.statusbar.DrawStatusBarFrameLayout"

    private data class ChatWindow(
        val layout: ChattingUILayout,
        val color: Int,
        val contrast: Boolean?,
        val addedLayoutFullscreen: Boolean,
        val wrapper: View?,
        var wallpaper: WallpaperLayout? = null,
    )

    private class WallpaperLayout(
        val view: ImageView,
        val unclippedParents: List<ViewGroup>,
        val originalScaleX: Float = view.scaleX,
        val originalScaleY: Float = view.scaleY,
        val originalPivotX: Float = view.pivotX,
        val originalPivotY: Float = view.pivotY,
        var lift: Int = 0,
    ) {
        fun restore() {
            view.scaleX = originalScaleX
            view.scaleY = originalScaleY
            view.pivotX = originalPivotX
            view.pivotY = originalPivotY
            unclippedParents.forEach { it.clipToPadding = true }
        }
    }

    private val activeChats = mutableMapOf<Activity, ChatWindow>()
    private val listeners = mutableMapOf<ChattingUILayout, ViewTreeObserver.OnGlobalLayoutListener>()

    override fun onEnable() {
        if (HostInfo.versionCode == 3220L) suppressHostStatusBarPaint()
        ChattingUILayout::class.reflekt().firstMethod {
            name = "onLayout"
            superclass()
        }.hookAfter {
            val layout = thisObject as? ChattingUILayout ?: return@hookAfter
            if (!isActive || !layout.isAttachedToWindow || layout in listeners) return@hookAfter
            val activity = generateSequence(layout.context) { (it as? ContextWrapper)?.baseContext }
                .filterIsInstance<Activity>().firstOrNull() ?: return@hookAfter
            // 嵌入式聊天与首页或归拢列表共用窗口，不能切换整个窗口的布局方式。
            val listener = ViewTreeObserver.OnGlobalLayoutListener {
                if (isActive) update(activity, layout, allowWindowLayoutChange = activity is ChattingUI)
            }
            listeners[layout] = listener
            layout.viewTreeObserver.addOnGlobalLayoutListener(listener)
            layout.addOnAttachStateChangeListener(detachListener)
            listener.onGlobalLayout()
        }
    }

    private fun suppressHostStatusBarPaint() {
        runCatching {
            val hostClass = ChattingUILayout::class.java.classLoader!!.loadClass(HOST_STATUS_LAYOUT)
            val draw = hostClass.getDeclaredMethod("dispatchDraw", Canvas::class.java)
            val background = hostClass.getDeclaredField("i").apply { isAccessible = true }
            val foreground = hostClass.getDeclaredField("m").apply { isAccessible = true }
            val colorsKey = "wcx.immersive.statusBarColors"
            registerUnhook(XposedBridge.hookMethod(draw, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) = executeHookAction(param) {
                    val view = thisObject as? View ?: return@executeHookAction
                    if (activeChats.values.none { it.wrapper === view && it.layout.isShown }) {
                        return@executeHookAction
                    }
                    // 只在当前聊天容器的这次绘制中透明化宿主色块。
                    setObjectExtra(colorsKey, intArrayOf(background.getInt(view), foreground.getInt(view)))
                    background.setInt(view, Color.TRANSPARENT)
                    foreground.setInt(view, Color.TRANSPARENT)
                }

                override fun afterHookedMethod(param: MethodHookParam) = executeHookAction(param) {
                    val colors = getObjectExtra(colorsKey) as? IntArray ?: return@executeHookAction
                    background.setInt(thisObject, colors[0])
                    foreground.setInt(thisObject, colors[1])
                }
            }))
        }.onFailure { WeLogger.w(TAG, "未能接入聊天容器状态栏绘制", it) }
    }

    private fun update(activity: Activity, layout: ChattingUILayout, allowWindowLayoutChange: Boolean) {
        val current = activeChats[activity]
        if (!layout.isShown || layout.width == 0 || layout.height == 0 || !layout.getGlobalVisibleRect(Rect())) {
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
            val wrapper = if (HostInfo.versionCode == 3220L) {
                generateSequence(layout.parent as? View) { it.parent as? View }
                    .firstOrNull { view ->
                        generateSequence<Class<*>>(view.javaClass) { it.superclass }
                            .any { it.name == HOST_STATUS_LAYOUT }
                    }
            } else null
            val chat = ChatWindow(
                layout, window.statusBarColor,
                if (Build.VERSION.SDK_INT >= 29) window.isStatusBarContrastEnforced else null,
                addedLayoutFullscreen,
                wrapper,
            )
            activeChats[activity] = chat
            if (addedLayoutFullscreen) decor.systemUiVisibility = flags or layoutFullscreen
            wrapper?.invalidate()
            val location = IntArray(2)
            layout.getLocationInWindow(location)
            WeLogger.i(TAG, "已应用聊天页沉浸布局 host=${activity.javaClass.simpleName} " +
                "inset=$statusTop chatTop=${location[1]} shared=${!allowWindowLayoutChange} " +
                "wrapper=${wrapper?.javaClass?.simpleName}")
            chat
        }
        if (HostInfo.versionCode == 3220L) extendWallpaper(state, statusTop)
        if (window.statusBarColor != Color.TRANSPARENT) window.statusBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29 && window.isStatusBarContrastEnforced) {
            window.isStatusBarContrastEnforced = false
        }
    }

    private fun extendWallpaper(state: ChatWindow, statusTop: Int) {
        val scope = generateSequence<View>(state.layout) { it.parent as? View }
            .firstOrNull { it.findViewById<View>(CHAT_WALLPAPER_ID) is ImageView }
        val image = scope?.findViewById<View>(CHAT_WALLPAPER_ID) as? ImageView
        val previous = state.wallpaper
        if (image !== previous?.view || image?.drawable == null) {
            previous?.restore()
            state.wallpaper = null
        }
        if (image?.drawable == null || !image.isShown || image.height <= 0) return
        val position = IntArray(2)
        image.getLocationInWindow(position)
        val top = position[1] + (state.wallpaper?.lift ?: 0)
        if (top !in 1..statusTop) {
            state.wallpaper?.restore()
            state.wallpaper = null
            return
        }
        val wallpaper = state.wallpaper ?: run {
            if (image.scaleX != 1f || image.scaleY != 1f) return
            val parents = generateSequence(image.parent as? View) { it.parent as? View }
                .takeWhile { it !== scope }.filterIsInstance<ViewGroup>().toList() + listOfNotNull(scope as? ViewGroup)
            val unclipped = parents.filter { it.clipToPadding && it.paddingTop > 0 }
            WallpaperLayout(image, unclipped).also {
                state.wallpaper = it
                unclipped.forEach { parent -> parent.clipToPadding = false }
            }
        }
        // 只缩放壁纸，以下沿为锚点，标题栏和输入框继续使用宿主原来的布局。
        val scale = 1f + top.toFloat() / image.height
        if (wallpaper.lift != top || image.scaleY != scale || image.pivotY != image.height.toFloat()) {
            image.pivotX = image.width / 2f
            image.pivotY = image.height.toFloat()
            image.scaleX = scale
            image.scaleY = scale
            wallpaper.lift = top
            WeLogger.i(TAG, "聊天壁纸已延伸至状态栏 top=$top")
        }
    }

    private fun restore(activity: Activity) {
        val state = activeChats.remove(activity) ?: return
        val window = activity.window
        val decor = window.decorView
        state.wallpaper?.restore()
        state.wrapper?.invalidate()
        if (state.addedLayoutFullscreen) {
            decor.systemUiVisibility = decor.systemUiVisibility and View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN.inv()
        }
        if (window.statusBarColor == Color.TRANSPARENT) window.statusBarColor = state.color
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
        runOnUiThread {
            listeners.keys.toList().forEach(::unobserve)
            activeChats.keys.toList().forEach(::restore)
        }
    }
}
