package com.Johnny.wcx.features.items.chat

import android.app.Activity
import android.content.ContextWrapper
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.PixelFormat
import android.graphics.Matrix
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.View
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

    private class ChatStatusStrip(
        private val layout: ChattingUILayout,
        private val decor: View,
    ) : Drawable(), ViewTreeObserver.OnPreDrawListener {
        private val wallpaperPosition = IntArray(2)
        private val decorPosition = IntArray(2)
        private val wallpaperMatrix = Matrix()
        private var wallpaper: ImageView? = null
        private var image: Drawable? = null
        private var wallpaperX = 0
        private var wallpaperY = 0
        private var wallpaperWidth = 0

        override fun onPreDraw(): Boolean {
            val current = generateSequence<View>(layout) { it.parent as? View }
                .firstNotNullOfOrNull { view ->
                    (view.findViewById<View>(CHAT_WALLPAPER_ID) as? ImageView)
                        ?.takeIf { it.isShown && it.width > 0 && it.height > 0 && it.drawable != null }
                }
            current?.getLocationInWindow(wallpaperPosition)
            decor.getLocationInWindow(decorPosition)
            val x = wallpaperPosition[0] - decorPosition[0]
            val y = wallpaperPosition[1] - decorPosition[1]
            val width = current?.width ?: 0
            val drawable = current?.drawable
            val matrix = current?.imageMatrix
            if (wallpaper !== current || image !== drawable || wallpaperX != x ||
                wallpaperY != y || wallpaperWidth != width || (matrix != null && wallpaperMatrix != matrix)
            ) {
                if (image !== drawable) {
                    WeLogger.i(TAG, "聊天状态栏背景切换 wallpaper=${drawable?.javaClass?.simpleName} x=$x y=$y")
                }
                wallpaper = current
                image = drawable
                wallpaperX = x
                wallpaperY = y
                wallpaperWidth = width
                if (matrix != null) wallpaperMatrix.set(matrix)
                invalidateSelf()
            }
            return true
        }

        override fun draw(canvas: Canvas) {
            val save = canvas.save()
            canvas.clipRect(bounds)
            canvas.drawColor(runCatching { layout.context.getColor(CHAT_BACKGROUND_COLOR) }
                .getOrDefault(if (layout.resources.configuration.uiMode and 0x30 == 0x20) 0xff191919.toInt() else 0xffededed.toInt()))
            layout.background?.takeUnless { it.bounds.isEmpty }?.draw(canvas)
            wallpaper?.let { view ->
                // 按窗口坐标对齐壁纸。顶部空出的区域沿用壁纸首行像素，衔接原图。
                val top = wallpaperY.coerceIn(bounds.top, bounds.bottom)
                if (top > bounds.top) {
                    val extension = canvas.save()
                    canvas.clipRect(bounds.left, bounds.top, bounds.right, top)
                    canvas.translate(wallpaperX.toFloat(), bounds.top.toFloat())
                    canvas.scale(1f, (top - bounds.top).toFloat())
                    view.draw(canvas)
                    canvas.restoreToCount(extension)
                }
                canvas.translate(wallpaperX.toFloat(), wallpaperY.toFloat())
                view.draw(canvas)
            }
            canvas.restoreToCount(save)
        }

        override fun setAlpha(alpha: Int) = Unit
        override fun setColorFilter(colorFilter: ColorFilter?) = Unit
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    private val activeChats = mutableMapOf<Activity, ChatWindow>()
    private val listeners = mutableMapOf<ChattingUILayout, ViewTreeObserver.OnGlobalLayoutListener>()

    override fun onEnable() {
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

    private fun update(activity: Activity, layout: ChattingUILayout, allowWindowLayoutChange: Boolean) {
        val current = activeChats[activity]
        if (!layout.isShown || layout.width == 0 || layout.height == 0 || !layout.getGlobalVisibleRect(android.graphics.Rect())) {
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
            val strip = if (HostInfo.versionCode == 3220L) ChatStatusStrip(layout, decor) else null
            val chat = ChatWindow(
                layout, window.statusBarColor,
                if (Build.VERSION.SDK_INT >= 29) window.isStatusBarContrastEnforced else null,
                addedLayoutFullscreen,
                strip,
            )
            activeChats[activity] = chat
            // 在宿主子视图之上绘制聊天背景，上方的系统状态栏保持透明。
            strip?.let {
                decor.overlay.add(it)
                decor.viewTreeObserver.addOnPreDrawListener(it)
            }
            if (addedLayoutFullscreen) decor.systemUiVisibility = flags or layoutFullscreen
            val location = IntArray(2)
            layout.getLocationInWindow(location)
            WeLogger.i(TAG, "已应用聊天页沉浸布局: host=${activity.javaClass.simpleName} " +
                "inset=$statusTop chatTop=${location[1]} shared=${!allowWindowLayoutChange} color=${chat.color}")
            chat
        }
        state.strip?.let {
            if (it.bounds.width() != decor.width || it.bounds.height() != statusTop) {
                it.setBounds(0, 0, decor.width, statusTop)
            }
            it.invalidateSelf()
        }
        if (window.statusBarColor != Color.TRANSPARENT) window.statusBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29 && window.isStatusBarContrastEnforced) {
            window.isStatusBarContrastEnforced = false
        }
    }

    private fun restore(activity: Activity) {
        val state = activeChats.remove(activity) ?: return
        val window = activity.window
        val decor = window.decorView
        state.strip?.let {
            if (decor.viewTreeObserver.isAlive) decor.viewTreeObserver.removeOnPreDrawListener(it)
            decor.overlay.remove(it)
        }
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
