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
import android.graphics.drawable.Drawable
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
    private const val WINDOW_ACTION_BAR = "androidx.appcompat.widget.ActionBarOverlayLayout"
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
        val standalone: Boolean,
        var statusTop: Int,
        val clearedTopPadding: MutableMap<View, Int> = mutableMapOf(),
        var skippedLayoutFrame: Boolean = false,
        var lastGeometry: String? = null,
        var title: View? = null,
        var titleOffset: TitleOffset? = null,
        var listPadding: ListPadding? = null,
        var bodyOverlap: BodyOverlap? = null,
        val location: IntArray = IntArray(2),
    )

    private data class TitleOffset(val view: View, val original: Float, val applied: Float)
    private data class ListPadding(val view: View, val original: Int, val applied: Int)

    private data class BodyOverlap(val body: View, val margin: Int, val applied: Int, val title: View, val z: Float, val appliedZ: Float)
    private class WindowBar(val originalOverlay: Boolean, var background: Drawable? = null)
    private val windowBars = java.util.WeakHashMap<View, WindowBar>()
    private var restoreWrapperInsets: java.lang.reflect.Method? = null
    private var setWindowOverlay: java.lang.reflect.Method? = null

    private data class PendingWindow(val activity: Activity, val flags: Int)

    private val pendingWindows = mutableMapOf<ChattingUILayout, PendingWindow>()
    private val activeChats = mutableMapOf<Activity, ChatWindow>()
    private val listeners = mutableMapOf<ChattingUILayout, ViewTreeObserver.OnPreDrawListener>()

    override fun onEnable() {
        if (HostInfo.versionCode == 3220L) {
            suppressHostStatusBarPaint()
            installStandaloneLayout()
        }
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
                    if (!isActive || activityFor(view) !is ChattingUI) return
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
                    if (!isActive || activityFor(view) !is ChattingUI) return
                    val original = overlay.getBoolean(view)
                    val state = windowBars.getOrPut(view) { WindowBar(original) }
                    // 内容按全高测量，原生标题与悬浮标题都留在窗口原有的标题栏层级。
                    if (!original) setter.invoke(view, true)
                    if (FloatingChatHeader.isActive && view.background != null) {
                        state.background = view.background
                        view.background = null
                    } else if (!FloatingChatHeader.isActive && view.background == null && state.background != null) {
                        view.background = state.background
                        state.background = null
                    }
                }
            }))
        }.onFailure { WeLogger.w(TAG, "未能让独立聊天内容延伸到标题栏下方", it) }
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
        // 独立窗口在微信应用 inset 时处理顶部占位，绘制阶段只处理标题安全距离。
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
        if (firstLayout) observeEntryDraw(layout)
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

    private val entryObservers = java.util.WeakHashMap<View, ViewTreeObserver.OnDrawListener>()

    internal fun observeEntryDraw(layout: View) {
        if (HostInfo.versionCode != 3220L || !layout.isAttachedToWindow || layout in entryObservers) return
        val activity = activityFor(layout) ?: return
        val observer = layout.viewTreeObserver
        if (!observer.isAlive) return
        val startedAt = SystemClock.uptimeMillis()
        val position = IntArray(2)
        val samples = mutableListOf<String>()
        val signature = "host=${activity.javaClass.simpleName} immersive=$isActive floating=${FloatingChatHeader.isActive}"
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

        if (FloatingChatHeader.isActive || HostInfo.versionCode != 3220L) return restoreListPadding(state)
        val bodyShift = if (state.standalone) 0 else extendBodyBehindTitle(state, title)
        val list = state.listPadding?.view?.takeIf { it.isAttachedToWindow }
            ?: layout.findViewById<View>(CHAT_LIST_ID) ?: return bodyShift != 0
        list.getLocationInWindow(state.location)
        // 键盘与表情面板会平移列表，计算顶部留白时使用它的静态布局位置。
        var translation = 0f
        var child: View? = list
        while (child != null && child !== layout) {
            translation += child.translationY
            child = child.parent as? View
        }
        val listTop = state.location[1] - translation.roundToInt() + bodyShift
        val extra = (originalTop + inset + title.height - listTop).coerceAtLeast(0)
        val oldPadding = state.listPadding
        val originalPadding = if (oldPadding?.view === list && oldPadding.applied == list.paddingTop) {
            oldPadding.original
        } else list.paddingTop
        val padding = originalPadding + extra
        if (extra == 0) state.listPadding = null
        if (list.paddingTop == padding) return bodyShift != 0
        if (extra != 0) state.listPadding = ListPadding(list, originalPadding, padding)
        list.setPadding(list.paddingLeft, padding, list.paddingRight, list.paddingBottom)
        return true
    }

    private fun extendBodyBehindTitle(state: ChatWindow, title: View): Int {
        val body = state.bodyOverlap?.body ?: state.layout.findViewById<View>(CHAT_BODY_ID) ?: return 0
        if (title.parent !== state.layout || body.parent !== state.layout) return 0
        val params = body.layoutParams as? ViewGroup.MarginLayoutParams ?: return 0
        val previous = state.bodyOverlap
        val margin = if (previous?.body === body && previous.applied == params.topMargin) {
            previous.margin
        } else params.topMargin
        val z = if (previous?.title === title && previous.appliedZ == title.translationZ) previous.z else title.translationZ
        val appliedZ = maxOf(z, body.z - title.elevation + 1f)
        val top = margin - title.height
        if (title.translationZ != appliedZ) title.translationZ = appliedZ
        val shift = top - params.topMargin
        if (shift == 0 && previous?.appliedZ == appliedZ) return 0
        state.bodyOverlap = BodyOverlap(body, margin, top, title, z, appliedZ)
        if (shift != 0) {
            params.topMargin = top
            body.requestLayout()
        }
        return shift
    }

    private fun restoreTitle(state: ChatWindow): Boolean {
        state.titleOffset?.let { offset ->
            if (offset.view.translationY == offset.applied) offset.view.translationY = offset.original
        }
        state.titleOffset = null
        val overlap = state.bodyOverlap
        state.bodyOverlap = null
        var changed = false
        if (overlap != null) {
            val params = overlap.body.layoutParams as? ViewGroup.MarginLayoutParams
            if (params != null && params.topMargin == overlap.applied) {
                params.topMargin = overlap.margin
                overlap.body.requestLayout()
                changed = true
            }
            if (overlap.title.translationZ == overlap.appliedZ) overlap.title.translationZ = overlap.z
        }
        return restoreListPadding(state) || changed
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
            val wrappers = activeChats.values.mapNotNull { it.wrapper }.distinct()
            activeChats.keys.toList().forEach(::restore)
            for ((view, state) in windowBars) {
                runCatching { setWindowOverlay?.invoke(view, state.originalOverlay || FloatingChatHeader.isActive) }
                if (view.background == null) state.background?.let { view.background = it }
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
