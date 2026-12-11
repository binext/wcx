package com.Johnny.wcx.features.items.chat

import android.app.Activity
import android.content.ContextWrapper
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowInsets
import androidx.core.view.WindowCompat
import com.Johnny.wcx.ui.utils.allViews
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
import kotlin.math.roundToInt

@Feature(
    name = "聊天页沉浸式透明状态栏",
    categories = ["聊天"],
    description = "聊天界面状态栏全透明，聊天背景向上延伸填充状态栏区域"
)
@Suppress("DEPRECATION")
object ImmersiveStatusBar : SwitchFeature() {
    override val defaultEnabled: Boolean = false

    private const val TAG = "ImmersiveStatusBar"
    private const val ACTION_BAR = "androidx.appcompat.widget.ActionBarContainer"
    private const val CHAT_LIST_ID = 0x7f0a1053
    private const val HOST_STATUS_LAYOUT = "com.tencent.mm.ui.statusbar.DrawStatusBarFrameLayout"

    private data class ChatWindow(
        val layout: ChattingUILayout,
        val color: Int,
        val contrast: Boolean?,
        val originalLayoutFlags: Int,
        val changedWindowLayout: Boolean,
        val wrapper: View?,
        val standalone: Boolean,
        var statusTop: Int,
        val clearedTopPadding: MutableMap<View, Int> = mutableMapOf(),
        var skippedLayoutFrame: Boolean = false,
        var lastGeometry: String? = null,
        var title: View? = null,
        var titleOffset: TitleOffset? = null,
        var listPadding: ListPadding? = null,
        val location: IntArray = IntArray(2),
    )

    private data class TitleOffset(val view: View, val original: Float, val applied: Float)
    private data class ListPadding(val view: View, val original: Int, val applied: Int)

    private data class PendingWindow(val activity: Activity, val flags: Int)

    private val pendingWindows = mutableMapOf<ChattingUILayout, PendingWindow>()
    private val activeChats = mutableMapOf<Activity, ChatWindow>()
    private val listeners = mutableMapOf<ChattingUILayout, ViewTreeObserver.OnPreDrawListener>()

    override fun onEnable() {
        if (HostInfo.versionCode == 3220L) suppressHostStatusBarPaint()
        ChattingUILayout::class.reflekt().firstMethodOrNull {
            name = "onAttachedToWindow"
            superclass()
        }?.hookAfter {
            val layout = thisObject as? ChattingUILayout ?: return@hookAfter
            if (!isActive || layout in pendingWindows || layout in listeners) return@hookAfter
            val activity = activityFor(layout) ?: return@hookAfter
            // 独立聊天窗口先建立沉浸布局，让第一次测量就使用新窗口边界。
            if (activity !is ChattingUI) return@hookAfter
            val window = activity.window
            val flags = window.decorView.systemUiVisibility
            if (flags and View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN != 0) return@hookAfter
            pendingWindows[layout] = PendingWindow(activity, flags and LAYOUT_FLAGS)
            layout.addOnAttachStateChangeListener(detachListener)
            WindowCompat.setDecorFitsSystemWindows(window, false)
        }
        ChattingUILayout::class.reflekt().firstMethod {
            name = "onLayout"
            superclass()
        }.hookAfter {
            val layout = thisObject as? ChattingUILayout ?: return@hookAfter
            if (!isActive || !layout.isAttachedToWindow || layout in listeners) return@hookAfter
            val activity = activityFor(layout) ?: return@hookAfter
            val visibleBounds = Rect()
            val listener = ViewTreeObserver.OnPreDrawListener {
                !isActive || update(activity, layout, visibleBounds)
            }
            listeners[layout] = listener
            layout.viewTreeObserver.addOnPreDrawListener(listener)
            if (layout !in pendingWindows) layout.addOnAttachStateChangeListener(detachListener)
        }
    }

    private fun activityFor(layout: View): Activity? =
        generateSequence(layout.context) { (it as? ContextWrapper)?.baseContext }
            .filterIsInstance<Activity>().firstOrNull()

    internal fun managesLayout(layout: View): Boolean =
        isActive && layout is ChattingUILayout && layout in listeners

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

    private fun update(activity: Activity, layout: ChattingUILayout, visibleBounds: Rect): Boolean {
        val current = activeChats[activity]
        if (!layout.isShown || layout.width == 0 || layout.height == 0 || !layout.getGlobalVisibleRect(visibleBounds)) {
            // 独立窗口在转场中可暂时不可见，窗口属性等视图脱离后统一恢复。
            if (current?.layout === layout && !current.standalone) restore(activity)
            return true
        }
        val window = activity.window
        val decor = window.decorView
        val statusTop = statusBarTop(decor) ?: return true
        if (statusTop == 0) {
            if (current?.layout === layout) {
                if (current.standalone) restoreTitle(current) else restore(activity)
            }
            return true
        }
        var layoutChanged = false
        val firstLayout = current?.layout !== layout
        val firstVisibleAt = if (firstLayout) SystemClock.uptimeMillis() else 0L
        val state = if (current != null && current.layout === layout) {
            current
        } else {
            restore(activity)
            val flags = decor.systemUiVisibility
            val pending = pendingWindows.remove(layout)
            // 归拢列表和内嵌会话共用窗口，仅在聊天子树中处理顶部占位。
            val isFolder = activity.javaClass.simpleName == "ConvBoxServiceConversationUI"
            val changeWindowLayout = !isFolder && flags and View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN == 0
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
                pending?.flags ?: (flags and LAYOUT_FLAGS),
                pending != null || changeWindowLayout,
                wrapper,
                activity is ChattingUI,
                statusTop,
            )
            activeChats[activity] = chat
            if (pending == null && changeWindowLayout) {
                WindowCompat.setDecorFitsSystemWindows(window, false)
                layoutChanged = true
            }
            wrapper?.invalidate()
            chat
        }
        state.statusTop = statusTop
        // 独立窗口的 EdgeToEdgeWrapperLayout 负责给窗口级标题栏分发 inset。
        // 保留它的原生占位，避免每次布局在宿主写入与模块清零之间来回切换。
        if (!state.standalone) {
            state.wrapper?.takeIf { it === layout.parent }
                ?.let { if (clearTopInset(state, it)) layoutChanged = true }
            if (clearTopInset(state, layout)) layoutChanged = true
        }
        if (applyTitleInset(state)) layoutChanged = true
        val location = state.location
        layout.getLocationInWindow(location)
        val geometry = "host=${activity.javaClass.simpleName} inset=$statusTop chatTop=${location[1]} " +
            "chatPadding=${layout.paddingTop} wrapper=${state.wrapper?.javaClass?.simpleName} " +
            "wrapperPadding=${state.wrapper?.paddingTop} windowChanged=${state.changedWindowLayout}"
        if (state.lastGeometry != geometry) {
            state.lastGeometry = geometry
            WeLogger.i(TAG, "聊天原生沉浸布局 $geometry")
        }
        if (window.statusBarColor != Color.TRANSPARENT) window.statusBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29 && window.isStatusBarContrastEnforced) {
            window.isStatusBarContrastEnforced = false
        }
        if (firstLayout && Build.VERSION.SDK_INT >= 29 && layout.isHardwareAccelerated) {
            val host = activity.javaClass.simpleName
            layout.viewTreeObserver.registerFrameCommitCallback {
                val elapsed = SystemClock.uptimeMillis() - firstVisibleAt
                WeLogger.d(TAG, "聊天首次可见布局到提交绘制 host=$host elapsed=${elapsed}ms")
            }
        }
        // 布局尚需重算时跳过这一帧，避免入场先显示旧的顶部坐标。
        if (FloatingChatHeader.isActive && (firstLayout || layoutChanged)) {
            FloatingChatHeader.onImmersiveLayoutReady(layout)
        }
        if (layoutChanged && !state.skippedLayoutFrame) {
            state.skippedLayoutFrame = true
            return false
        }
        return true
    }

    private const val LAYOUT_FLAGS = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
        View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION

    private fun clearTopInset(state: ChatWindow, view: View): Boolean {
        val top = view.paddingTop
        if (top !in 1..state.statusTop) return false
        state.clearedTopPadding[view] = top
        view.setPadding(view.paddingLeft, 0, view.paddingRight, view.paddingBottom)
        return true
    }

    private fun applyTitleInset(state: ChatWindow): Boolean {
        if (!state.standalone && FloatingChatHeader.isActive) return restoreTitle(state)
        val layout = state.layout
        val title = state.title?.takeIf { it.isAttachedToWindow } ?: run {
            val scope = if (state.standalone) layout.rootView else layout
            scope.allViews.firstOrNull { it.javaClass.name == ACTION_BAR && it.isAttachedToWindow }
                ?.also { state.title = it } ?: return false
        }
        if (!title.isShown || title.height <= 0) return false
        if (state.titleOffset?.view !== title) restoreTitle(state)

        val previous = state.titleOffset
        val current = title.translationY
        val original = if (previous != null && previous.applied == current) previous.original else current
        title.getLocationInWindow(state.location)
        val originalTop = state.location[1] - (current - original).roundToInt()
        val inset = (state.statusTop - originalTop).coerceIn(0, state.statusTop)
        val applied = original + inset
        if (current != applied) title.translationY = applied
        if (inset == 0) {
            state.titleOffset = null
        } else if (previous == null || previous.applied != applied || previous.original != original) {
            state.titleOffset = TitleOffset(title, original, applied)
        }

        if (FloatingChatHeader.isActive || HostInfo.versionCode != 3220L || inset == 0) {
            return restoreListPadding(state)
        }
        val list = state.listPadding?.view?.takeIf { it.isAttachedToWindow }
            ?: layout.findViewById<View>(CHAT_LIST_ID) ?: return false
        list.getLocationInWindow(state.location)
        val originalBottom = originalTop + title.height
        val available = (state.location[1] - originalBottom).coerceAtLeast(0)
        val extra = (inset - available).coerceAtLeast(0)
        val oldPadding = state.listPadding
        val originalPadding = if (oldPadding?.view === list && oldPadding.applied == list.paddingTop) {
            oldPadding.original
        } else list.paddingTop
        val padding = originalPadding + extra
        if (extra == 0) state.listPadding = null
        if (list.paddingTop == padding) return false
        if (extra != 0) state.listPadding = ListPadding(list, originalPadding, padding)
        list.setPadding(list.paddingLeft, padding, list.paddingRight, list.paddingBottom)
        return true
    }

    private fun restoreTitle(state: ChatWindow): Boolean {
        state.titleOffset?.let { offset ->
            if (offset.view.translationY == offset.applied) offset.view.translationY = offset.original
        }
        state.titleOffset = null
        return restoreListPadding(state)
    }

    private fun restoreListPadding(state: ChatWindow): Boolean {
        val padding = state.listPadding ?: return false
        state.listPadding = null
        val list = padding.view
        if (list.paddingTop != padding.applied) return false
        list.setPadding(list.paddingLeft, padding.original, list.paddingRight, list.paddingBottom)
        return true
    }

    private fun statusBarTop(view: View): Int? {
        val insets = view.rootWindowInsets ?: return null
        return if (Build.VERSION.SDK_INT >= 30) {
            insets.getInsets(WindowInsets.Type.statusBars()).top
        } else {
            insets.systemWindowInsetTop
        }
    }

    // 标题栏可能先于沉浸监听完成布局，此时使用同一个窗口的实际 inset。
    internal fun headerInset(layout: View): Int {
        if (!isActive || layout !is ChattingUILayout || !layout.isAttachedToWindow) return 0
        val statusTop = activeChats.values.firstOrNull { it.layout === layout }?.statusTop
            ?: statusBarTop(layout) ?: return 0
        val location = IntArray(2)
        layout.getLocationInWindow(location)
        return (statusTop - location[1] - layout.paddingTop).coerceIn(0, statusTop)
    }

    private fun restore(activity: Activity) {
        val state = activeChats.remove(activity) ?: return
        val window = activity.window
        restoreTitle(state)
        for ((view, top) in state.clearedTopPadding) {
            if (view.paddingTop == 0) {
                view.setPadding(view.paddingLeft, top, view.paddingRight, view.paddingBottom)
            }
        }
        state.wrapper?.invalidate()
        if (state.changedWindowLayout) {
            restoreWindowLayout(activity, state.originalLayoutFlags)
        }
        if (window.statusBarColor == Color.TRANSPARENT) window.statusBarColor = state.color
        if (Build.VERSION.SDK_INT >= 29 && state.contrast != null) {
            window.isStatusBarContrastEnforced = state.contrast
        }
        if (state.layout.isAttachedToWindow && FloatingChatHeader.isActive) {
            FloatingChatHeader.onImmersiveLayoutReady(state.layout)
        }
        WeLogger.i(TAG, "已恢复聊天页状态栏: ${activity.javaClass.simpleName}")
    }

    private fun restoreWindowLayout(activity: Activity, flags: Int) {
        val window = activity.window
        val decor = window.decorView
        WindowCompat.setDecorFitsSystemWindows(window, true)
        decor.systemUiVisibility = (decor.systemUiVisibility and LAYOUT_FLAGS.inv()) or flags
    }

    private val detachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) = Unit

        override fun onViewDetachedFromWindow(v: View) {
            val layout = v as? ChattingUILayout ?: return
            pendingWindows.remove(layout)?.let { restoreWindowLayout(it.activity, it.flags) }
            if (layout !in listeners) {
                layout.removeOnAttachStateChangeListener(this)
                return
            }
            unobserve(layout)
            activeChats.entries.firstOrNull { it.value.layout === layout }?.key?.let(::restore)
        }
    }

    private fun unobserve(layout: ChattingUILayout) {
        val listener = listeners.remove(layout) ?: return
        if (layout.viewTreeObserver.isAlive) layout.viewTreeObserver.removeOnPreDrawListener(listener)
        layout.removeOnAttachStateChangeListener(detachListener)
    }

    override fun onDisable() {
        runOnUiThread {
            for ((layout, pending) in pendingWindows) {
                restoreWindowLayout(pending.activity, pending.flags)
                layout.removeOnAttachStateChangeListener(detachListener)
            }
            pendingWindows.clear()
            listeners.keys.toList().forEach(::unobserve)
            activeChats.keys.toList().forEach(::restore)
        }
    }
}
