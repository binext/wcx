package com.Johnny.wcx.features.items.chat

import android.app.Activity
import android.content.ContextWrapper
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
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

@Feature(
    name = "聊天页沉浸式透明状态栏",
    categories = ["聊天"],
    description = "与悬浮标题栏同时开启时，聊天内容延伸到透明状态栏后方"
)
@Suppress("DEPRECATION")
object ImmersiveStatusBar : SwitchFeature() {
    override val defaultEnabled: Boolean = false

    private const val TAG = "ImmersiveStatusBar"
    private const val ACTION_BAR = "androidx.appcompat.widget.ActionBarContainer"
    private const val WINDOW_ACTION_BAR = "androidx.appcompat.widget.ActionBarOverlayLayout"
    private const val CONTENT_FRAME = "androidx.appcompat.widget.ContentFrameLayout"
    private const val EDGE_WRAPPER = "com.tencent.mm.ui.widget.EdgeToEdgeWrapperLayout"
    private const val CHAT_BODY_ID = 0x7f0a109b
    private const val CHAT_LIST_ID = 0x7f0a1053
    private const val HOST_STATUS_LAYOUT = "com.tencent.mm.ui.statusbar.DrawStatusBarFrameLayout"

    private data class ChatWindow(
        val layout: ChattingUILayout,
        val color: Int,
        val contrast: Boolean?,
        val originalLayoutFlags: Int,
        val changedWindowLayout: Boolean,
        val wrapper: View?,
        val statusPainter: View?,
        val standalone: Boolean,
        var statusTop: Int,
        val clearedTopPadding: MutableMap<View, Int> = mutableMapOf(),
        var lastGeometry: String? = null,
        var title: View? = null,
        var titleOffset: TitleOffset? = null,
        val location: IntArray = IntArray(2),
    )

    private data class TitleOffset(val view: View, val original: Float, val applied: Float)
    private val windowBars = java.util.WeakHashMap<View, Boolean>()
    private var measuringWindowBar: View? = null
    private var restoreWrapperInsets: java.lang.reflect.Method? = null
    private var setWindowOverlay: java.lang.reflect.Method? = null

    private val activeChats = mutableMapOf<Activity, ChatWindow>()
    private val listeners = mutableMapOf<ChattingUILayout, ViewTreeObserver.OnPreDrawListener>()

    internal val isEffective: Boolean
        get() = isActive && FloatingChatHeader.isActive

    override fun onEnable() {
        if (HostInfo.versionCode == 3220L) {
            suppressHostStatusBarPaint()
            installStandaloneLayout()
            installStandaloneContentInsets()
        }
    }

    internal fun prepareLayout(layout: ChattingUILayout) {
        if (!isEffective || !layout.isAttachedToWindow || !layout.isShown) return
        val activity = activityFor(layout) ?: return
        val decor = activity.window.decorView
        val statusTop = statusBarTop(decor) ?: return
        if (statusTop == 0) return
        val current = activeChats[activity]
        val state = if (current?.layout === layout) current else {
            restore(activity)
            val flags = decor.systemUiVisibility
            // 归拢列表与聊天共享窗口，仅处理聊天自己的顶部 padding。
            val folder = activity.javaClass.simpleName == "ConvBoxServiceConversationUI"
            val changeWindow = !folder && flags and View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN == 0
            val parents = generateSequence(layout.parent as? View) { it.parent as? View }
            val wrapper = parents.firstOrNull { it.javaClass.name == EDGE_WRAPPER }
            val statusPainter = if (HostInfo.versionCode == 3220L) {
                parents.firstOrNull { view ->
                    generateSequence<Class<*>>(view.javaClass) { it.superclass }
                        .any { it.name == HOST_STATUS_LAYOUT }
                }
            } else null
            val window = activity.window
            ChatWindow(
                layout, window.statusBarColor,
                if (Build.VERSION.SDK_INT >= 29) window.isStatusBarContrastEnforced else null,
                flags and LAYOUT_FLAGS, changeWindow, wrapper, statusPainter, activity is ChattingUI, statusTop,
            ).also {
                activeChats[activity] = it
                if (changeWindow) WindowCompat.setDecorFitsSystemWindows(window, false)
                statusPainter?.invalidate()
                observeChat(activity, layout)
                observeEntryDraw(layout)
            }
        }
        state.statusTop = statusTop
        if (!state.standalone) {
            state.wrapper?.takeIf { it === layout.parent }?.let { clearTopInset(state, it) }
            clearTopInset(state, layout)
        }
        val window = activity.window
        if (window.statusBarColor != Color.TRANSPARENT) window.statusBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= 29 && window.isStatusBarContrastEnforced) {
            window.isStatusBarContrastEnforced = false
        }
    }

    private fun observeChat(activity: Activity, layout: ChattingUILayout) {
        if (layout in listeners) return
        val listener = ViewTreeObserver.OnPreDrawListener {
            val state = activeChats[activity]
            if (state?.layout === layout) {
                if (!isEffective || (!state.standalone && !layout.isShown)) {
                    restore(activity)
                } else if (state.standalone) {
                    // 独立窗口的标题仍由 AppCompat 排版，只平移标题卡以避开状态栏。
                    applyTitleInset(state)
                }
            }
            true
        }
        listeners[layout] = listener
        layout.viewTreeObserver.addOnPreDrawListener(listener)
        layout.addOnAttachStateChangeListener(detachListener)
    }

    private fun activityFor(layout: View): Activity? =
        generateSequence(layout.context) { (it as? ContextWrapper)?.baseContext }
            .filterIsInstance<Activity>().firstOrNull()

    private fun installStandaloneLayout() {
        val loader = ChattingUILayout::class.java.classLoader ?: return
        runCatching {
            val wrapper = loader.loadClass(EDGE_WRAPPER)
            val strategy = wrapper.getDeclaredField("D").apply { isAccessible = true }
            val hide = strategy.type.enumConstants.first { (it as Enum<*>).name == "ALWAYS_HIDE" }
            val applyInsets = wrapper.declaredMethods.single { it.name == "V" && it.parameterCount == 4 }
            restoreWrapperInsets = wrapper.getDeclaredMethod("Y")
            // 让微信在应用 inset 时直接得出零顶部占位，底部与侧边继续走原逻辑。
            registerUnhook(XposedBridge.hookMethod(applyInsets, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val view = param.thisObject as View
                    if (!isEffective || activityFor(view) !is ChattingUI) return
                    param.setObjectExtra("wcx_status_strategy", strategy.get(view))
                    strategy.set(view, hide)
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    val previous = param.getObjectExtra("wcx_status_strategy") ?: return
                    strategy.set(param.thisObject, previous)
                }
            }))
        }.onFailure { WeLogger.w(TAG, "未能接入独立聊天窗口顶部占位", it) }

        runCatching {
            val bar = loader.loadClass(WINDOW_ACTION_BAR)
            val overlay = bar.getDeclaredField("n").apply { isAccessible = true }
            val setter = bar.getMethod("setOverlayMode", Boolean::class.javaPrimitiveType)
            setWindowOverlay = setter
            val measure = bar.getDeclaredMethod("onMeasure", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            registerUnhook(XposedBridge.hookMethod(measure, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val view = param.thisObject as View
                    if (!isEffective || activityFor(view) !is ChattingUI) return
                    val original = overlay.getBoolean(view)
                    windowBars.putIfAbsent(view, original)
                    // 内容按全高测量，悬浮标题仍留在窗口原有的标题栏层级。
                    if (!original) setter.invoke(view, true)
                    param.setObjectExtra("wcx_measuring_window_bar", measuringWindowBar)
                    measuringWindowBar = view
                }

                override fun afterHookedMethod(param: MethodHookParam) {
                    if (measuringWindowBar === param.thisObject) {
                        measuringWindowBar = param.getObjectExtra("wcx_measuring_window_bar") as? View
                    }
                }
            }))
        }.onFailure { WeLogger.w(TAG, "未能让独立聊天内容延伸到标题栏下方", it) }
    }

    private fun installStandaloneContentInsets() {
        runCatching {
            val loader = ChattingUILayout::class.java.classLoader ?: return
            val content = loader.loadClass(CONTENT_FRAME)
            val dispatch = content.getMethod("dispatchApplyWindowInsets", WindowInsets::class.java)
            dispatch.hookBefore {
                if (!isEffective) return@hookBefore
                val view = thisObject as? View ?: return@hookBefore
                val parent = view.parent as? View ?: return@hookBefore
                if (parent !== measuringWindowBar || !content.isInstance(view)) return@hookBefore
                val insets = args[0] as WindowInsets
                if (insets.systemWindowInsetTop == 0) return@hookBefore
                // AppCompat 在测量时会把标题栏高度下发给内容区，只去掉这份顶部占位。
                args[0] = insets.replaceSystemWindowInsets(
                    insets.systemWindowInsetLeft, 0,
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom,
                )
            }
        }.onFailure { WeLogger.w(TAG, "未能接入独立聊天内容区的顶部留白", it) }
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
                    if (!isEffective || activeChats.values.none { it.statusPainter === view && it.layout.isShown }) {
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

    private const val LAYOUT_FLAGS = View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
        View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION

    private fun clearTopInset(state: ChatWindow, view: View): Boolean {
        val top = view.paddingTop
        if (top !in 1..state.statusTop) return false
        state.clearedTopPadding[view] = top
        view.setPadding(view.paddingLeft, 0, view.paddingRight, view.paddingBottom)
        return true
    }

    private val entryObservers = java.util.WeakHashMap<View, ViewTreeObserver.OnDrawListener>()

    internal fun observeEntryDraw(layout: View) {
        if (HostInfo.versionCode != 3220L || !layout.isAttachedToWindow || layout in entryObservers) return
        val activity = activityFor(layout) ?: return
        val observer = layout.viewTreeObserver
        if (!observer.isAlive) return
        val startedAt = SystemClock.uptimeMillis()
        val position = IntArray(2)
        val samples = mutableListOf<String>()
        val signature = "host=${activity.javaClass.simpleName} immersive=$isEffective floating=${FloatingChatHeader.isActive}"
        var previous: String? = null
        var title: View? = null
        fun bounds(view: View?): String {
            if (view == null || !view.isShown) return "-"
            view.getLocationInWindow(position)
            return "${position[1]}/${view.height}/${view.paddingTop}"
        }
        val listener = ViewTreeObserver.OnDrawListener {
            if (!layout.isShown || layout.height == 0 || samples.size >= 8) return@OnDrawListener
            val body = layout.findViewById<View>(CHAT_BODY_ID)
            val list = layout.findViewById<ViewGroup>(CHAT_LIST_ID)
            if (title?.isAttachedToWindow != true) {
                val scope = if (activity is ChattingUI) layout.rootView else layout.parent as? View ?: layout
                title = scope.allViews.firstOrNull { it.javaClass.name == ACTION_BAR && it.isShown }
            }
            val parents = generateSequence(layout.parent as? View) { it.parent as? View }
                .take(6).joinToString(">") { "${it.javaClass.simpleName}:${bounds(it)}" }
            val firstRow = list?.getChildAt(0)
            val geometry = "root=${bounds(layout)} parents=$parents " +
                "title=${bounds(title)} body=${bounds(body)} " +
                "list=${bounds(list)} row=${bounds(firstRow)}"
            if (previous != geometry) {
                previous = geometry
                samples += "${SystemClock.uptimeMillis() - startedAt}ms $geometry"
            }
        }
        entryObservers[layout] = listener
        observer.addOnDrawListener(listener)
        // 只观察自然发生的绘制，并在这一轮结束后合并输出坐标，不触发额外帧。
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            entryObservers.remove(layout)
            if (observer.isAlive) observer.removeOnDrawListener(listener)
            if (samples.isNotEmpty()) WeLogger.i(TAG, "进场绘制 $signature ${samples.joinToString(" | ")}")
        }, 450L)
    }

    private fun applyTitleInset(state: ChatWindow) {
        val layout = state.layout
        val title = state.title?.takeIf { it.isAttachedToWindow } ?: run {
            layout.rootView.allViews.firstOrNull { it.javaClass.name == ACTION_BAR && it.isAttachedToWindow }
                ?.also { state.title = it } ?: return
        }
        if (!title.isShown || title.height <= 0) return
        if (state.titleOffset?.view !== title) restoreTitle(state)

        val previous = state.titleOffset
        val current = title.translationY
        val original = if (previous != null && previous.applied == current) previous.original else current
        title.getLocationInWindow(state.location)
        val originalTop = state.location[1] - (current - original).toInt()
        val inset = (state.statusTop - originalTop).coerceIn(0, state.statusTop)
        val applied = original + inset
        if (current != applied) title.translationY = applied
        if (inset == 0) {
            state.titleOffset = null
        } else if (previous == null || previous.applied != applied || previous.original != original) {
            state.titleOffset = TitleOffset(title, original, applied)
        }

    }

    private fun restoreTitle(state: ChatWindow) {
        state.titleOffset?.let { offset ->
            if (offset.view.translationY == offset.applied) offset.view.translationY = offset.original
        }
        state.titleOffset = null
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
        if (!isEffective || layout !is ChattingUILayout || !layout.isAttachedToWindow) return 0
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
        state.statusPainter?.invalidate()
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

    override fun onDisable() = restoreLayouts()

    internal fun restoreLayouts() {
        runOnUiThread {
            listeners.keys.toList().forEach(::unobserve)
            val wrappers = activeChats.values.mapNotNull { it.wrapper }.distinct()
            activeChats.keys.toList().forEach(::restore)
            for ((view, originalOverlay) in windowBars) {
                runCatching { setWindowOverlay?.invoke(view, originalOverlay || FloatingChatHeader.isActive) }
                view.requestLayout()
            }
            windowBars.clear()
            for (wrapper in wrappers) {
                if (wrapper.isAttachedToWindow && wrapper.javaClass.name == EDGE_WRAPPER) {
                    runCatching { restoreWrapperInsets?.invoke(wrapper) }
                }
            }
        }
    }
}
