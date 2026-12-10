package com.Johnny.wcx.features.items.chat

import android.app.Activity
import android.graphics.Outline
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.widget.ImageView
import androidx.activity.ComponentActivity
import androidx.compose.material3.ListItem
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.tencent.mm.pluginsdk.ui.chat.ChatFooter
import com.tencent.mm.pluginsdk.ui.chat.ChattingUILayout
import com.tencent.mm.ui.chatting.ChattingUI
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import dev.ujhhgtg.reflekt.reflekt
import com.Johnny.wcx.features.core.ClickableFeature
import com.Johnny.wcx.features.core.Feature
import com.Johnny.wcx.features.core.ILateAttach
import com.Johnny.wcx.preferences.WePrefs.Companion.prefOption
import com.Johnny.wcx.ui.content.AlertDialogContent
import com.Johnny.wcx.ui.content.Button
import com.Johnny.wcx.ui.content.DefaultColumn
import com.Johnny.wcx.ui.content.TextButton
import com.Johnny.wcx.ui.utils.showComposeDialog
import com.Johnny.wcx.utils.WeLogger
import com.Johnny.wcx.utils.HostInfo
import com.Johnny.wcx.utils.android.getTopMostActivity
import kotlin.math.roundToInt

@Feature(
    name = "悬浮输入框",
    categories = ["聊天"],
    description = "将聊天输入框改为悬浮卡片形式, 带有圆角、阴影和侧边距"
)
object FloatingChatFooter : ClickableFeature(), ILateAttach {

    private const val TAG = "FloatingChatFooter"
    private const val CHAT_WALLPAPER_ID = 0x7f0a0f6d

    private const val DEFAULT_CORNER_RADIUS = 24
    private const val DEFAULT_SIDE_MARGIN = 12
    private const val DEFAULT_BOTTOM_GAP = 4
    private const val DEFAULT_ELEVATION = 4

    private const val MIN_CORNER_RADIUS = 0
    private const val MAX_CORNER_RADIUS = 32
    private const val MIN_SIDE_MARGIN = 0
    private const val MAX_SIDE_MARGIN = 32
    private const val MIN_BOTTOM_GAP = 0
    private const val MAX_BOTTOM_GAP = 24
    private const val MIN_ELEVATION = 0
    private const val MAX_ELEVATION = 16

    private var cornerRadiusDp by prefOption("floating_chat_footer_corner_radius", DEFAULT_CORNER_RADIUS)
    private var sideMarginDp by prefOption("floating_chat_footer_side_margin", DEFAULT_SIDE_MARGIN)
    private var bottomGapDp by prefOption("floating_chat_footer_bottom_gap", DEFAULT_BOTTOM_GAP)
    private var elevationDp by prefOption("floating_chat_footer_elevation", DEFAULT_ELEVATION)

    // 使用微信保留的 getter，避免绑定 8.0.80 的混淆字段名或资源 ID。
    private val appPanelGetter by lazy {
        runCatching { ChatFooter::class.java.getMethod("getAppPanel") }.getOrNull()
    }

    override fun onEnable() {
        val reflekt = ChatFooter::class.reflekt()

        // Outline + elevation can be set immediately after construction (no LayoutParams needed).
        //
        // 不能用 ChatFooter::class.constructor：reflekt 默认按「无参构造器」匹配，而 ChatFooter
        // 只有 (Context, AttributeSet) / (Context, AttributeSet, int)，会抛
        // "No constructor matching conditions" —— onEnable 直接失败，整个悬浮输入框就不生效。
        // 这里直接遍历所有构造器逐个挂（和聊天工具栏那次踩的是同一个坑）。
        runCatching {
            ChatFooter::class.java.declaredConstructors.forEach { ctor ->
                runCatching {
                    XposedBridge.hookMethod(
                        ctor,
                        object : XC_MethodHook() {
                            override fun afterHookedMethod(param: XC_MethodHook.MethodHookParam) {
                                (param.thisObject as? ChatFooter)?.let(::applyDrawingStyle)
                            }
                        },
                    )
                }
            }
        }.onFailure { com.Johnny.wcx.utils.WeLogger.w(TAG, "挂 ChatFooter 构造器失败", it) }

        // Side margins must wait until onAttachedToWindow: LayoutParams is set by the parent
        // ViewGroup (ChattingScrollLayout) when it calls addView(), which happens after the
        // constructor returns. It is guaranteed to be non-null by the time the view attaches.
        runCatching {
            reflekt.firstMethod { name = "onAttachedToWindow" }.hookAfter {
                val footer = thisObject as ChatFooter
                applySideMargins(footer)
                watchBottomGap(footer)
            }
        }.onFailure { com.Johnny.wcx.utils.WeLogger.w(TAG, "挂 onAttachedToWindow 失败", it) }

        // Notification jump (and other non-standard entry paths) can bypass the normal
        // ChatFooter creation lifecycle. Re-check on every ChattingUI.onResume and re-apply
        // the floating style if the footer exists but hasn't been styled yet.
        runCatching {
            ChattingUI::class.reflekt().firstMethod { name = "onResume" }.hookAfter {
                val activity = thisObject as? ChattingUI ?: return@hookAfter
                val footer = findChatFooter(activity) ?: return@hookAfter
                applyDrawingStyle(footer)
                applySideMargins(footer)
                watchBottomGap(footer)
            }
        }.onFailure { com.Johnny.wcx.utils.WeLogger.w(TAG, "挂 ChattingUI.onResume 失败", it) }

        // footer 销毁时摘掉逐帧监听，否则会话关掉后监听仍挂在游离 observer 上空转
        runCatching {
            ChatFooter::class.reflekt().firstMethod { name = "onDetachedFromWindow" }.hookAfter {
                (thisObject as? ChatFooter)?.let { unwatchBottomGap(it) }
            }
        }.onFailure { com.Johnny.wcx.utils.WeLogger.w(TAG, "挂 onDetachedFromWindow 失败", it) }
    }

    /**
     * 装载完成后的补挂（见 [ILateAttach]）：v349 起装载在后台线程进行，冷启动时
     * ChatFooter 可能先于我们的 hook 建好。这里给已经创建的输入框补上样式和监听。
     */
    override fun onLoaderReady() {
        if (!isActive) return
        runCatching {
            val activity = getTopMostActivity() ?: return@runCatching
            // 只在聊天页做遍历：首页等其他页面的视图树不扫（避免无谓的主线程开销）。
            if (!activity.javaClass.name.contains("Chatting")) return@runCatching
            val footer = findChatFooter(activity) ?: return@runCatching
            applyDrawingStyle(footer)
            applySideMargins(footer)
            watchBottomGap(footer)
            WeLogger.i(TAG, "late attach: applied floating style to existing footer (${activity.javaClass.simpleName})")
        }.onFailure { WeLogger.w(TAG, "onLoaderReady failed", it) }
    }

    /** Sets the outline provider, corner clipping, and elevation — all drawing properties
     *  that don't require LayoutParams. Safe to call from the constructor hook. */
    private fun applyDrawingStyle(footer: ChatFooter) {
        val density = footer.resources.displayMetrics.density
        // getOutline 每帧都调用，先把 dp 换算成像素快照，不要在里面读 MMKV。
        val radiusPx = cornerRadiusDp * density

        footer.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val height = view.height.coerceAtLeast(1)
                val bottom = (watchedGap[footer]?.outlineBottom ?: height).coerceIn(1, height)
                outline.setRoundRect(0, 0, view.width.coerceAtLeast(1), bottom, radiusPx)
            }
        }
        footer.clipToOutline = true
        footer.elevation = elevationDp * density
        WeLogger.d(TAG, "applied drawing style: corner=${cornerRadiusDp}dp elev=${elevationDp}dp")
    }

    /** 当前窗口是否正在显示输入法（API 30 以下拿不到，返回 false 走「按位移判断」的旧分支）。 */
    private fun isImeVisible(view: View): Boolean {
        if (android.os.Build.VERSION.SDK_INT < 30) return false
        val insets = view.rootWindowInsets ?: return false
        return try {
            insets.isVisible(android.view.WindowInsets.Type.ime())
        } catch (t: Throwable) {
            false
        }
    }

    /** Applies left/right margins so the footer appears as a floating card inset from the
     *  screen edges. Called from onAttachedToWindow where LayoutParams is guaranteed non-null. */
    private fun applySideMargins(footer: ChatFooter) {
        val lp = footer.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        val sideMarginPx = (sideMarginDp * footer.resources.displayMetrics.density).toInt()
        if (lp.leftMargin == sideMarginPx && lp.rightMargin == sideMarginPx) return
        lp.leftMargin = sideMarginPx
        lp.rightMargin = sideMarginPx
        footer.requestLayout()
    }

    private class WatchedGap(val observer: ViewTreeObserver) {
        lateinit var preDraw: ViewTreeObserver.OnPreDrawListener
        lateinit var onLayout: View.OnLayoutChangeListener
        var gap = 0
        var outlineBottom: Int? = null
        var appPanel: View? = null
        var appPanelLookupFailed = false
        var wallpaper: ImageView? = null
        var wallpaperBottom: Int? = null
        var extendedBottom: Int? = null
        val clipping = mutableMapOf<ViewGroup, Pair<Boolean, Boolean>>()
    }

    private val watchedGap = java.util.WeakHashMap<ChatFooter, WatchedGap>()

    private fun appPanelBottom(footer: ChatFooter, state: WatchedGap): Int? {
        if (state.appPanelLookupFailed) return null
        val panel = state.appPanel ?: runCatching { appPanelGetter?.invoke(footer) as? View }
            .onFailure {
                state.appPanelLookupFailed = true
                WeLogger.w(TAG, "读取微信加号面板失败", it)
            }
            .getOrNull()?.also { state.appPanel = it } ?: return null
        if (panel.height <= 0) return null
        var child = panel
        var bottom = panel.height.toFloat()
        while (child !== footer) {
            if (child.visibility != View.VISIBLE) return null
            val parent = child.parent as? View ?: run {
                state.appPanel = null
                return null
            }
            bottom += child.y - parent.scrollY
            child = parent
        }
        return bottom.roundToInt()
    }

    private fun updateFloatingBounds(footer: ChatFooter, state: WatchedGap) {
        val parent = footer.parent as? View ?: return
        if (parent.height <= 0 || footer.height <= 0) return

        val layoutTop = footer.top + state.gap
        val hostShift = footer.translationY
        val viewport = parent.height + parent.scrollY - layoutTop
        val panelBottom = appPanelBottom(footer, state)
        val imeVisible = isImeVisible(footer)
        val outlineBottom = when {
            // 加号面板开始展开时输入法还可能可见，优先按可见面板的真实底边算。
            // 仅裁掉宿主当前视口之外的部分，整块内容随微信原有动画展开。
            panelBottom != null -> minOf(panelBottom, (viewport - hostShift).roundToInt())
            imeVisible || hostShift >= -1f -> viewport
            else -> footer.height
        }.coerceIn(1, footer.height)

        val gap = (bottomGapDp * footer.resources.displayMetrics.density).roundToInt()
        if (gap != state.gap) {
            // 微信用 translationY 驱动面板和聊天列表联动。间距使用独立的位置偏移，
            // 不改 bottomMargin，不参与下一次测量，也不会写进微信的动画起点。
            footer.offsetTopAndBottom(state.gap - gap)
            state.gap = gap
        }
        if (outlineBottom != state.outlineBottom) {
            state.outlineBottom = outlineBottom
            footer.invalidateOutline()
        }
        if (HostInfo.versionCode == 3220L) {
            if (imeVisible || panelBottom != null || hostShift < -1f) {
                restoreWallpaper(state)
            } else {
                extendWallpaper(footer, state, outlineBottom)
            }
        }
    }

    private fun extendWallpaper(footer: ChatFooter, state: WatchedGap, outlineBottom: Int) {
        val parent = footer.parent as? ViewGroup ?: return
        val chat = generateSequence<View>(parent) { it.parent as? View }
            .filterIsInstance<ChattingUILayout>().firstOrNull() ?: return
        val wallpaper = state.wallpaper?.takeIf { it.isAttachedToWindow }
            ?: generateSequence<View>(chat) { it.parent as? View }
                .firstNotNullOfOrNull { it.findViewById<View>(CHAT_WALLPAPER_ID) as? ImageView }
            ?: return
        if (wallpaper.drawable == null || !wallpaper.isShown || wallpaper.height <= 0) {
            restoreWallpaper(state)
            return
        }
        if (wallpaper !== state.wallpaper) {
            restoreWallpaper(state)
            state.wallpaper = wallpaper
        }
        val position = IntArray(2)
        val parentBounds = Rect()
        if (!parent.getGlobalVisibleRect(parentBounds)) return
        // 所有坐标都使用屏幕坐标，底部限定在输入框所属的宿主视口内。
        footer.getLocationOnScreen(position)
        val footerTop = position[1]
        val target = minOf(parentBounds.bottom, footerTop + outlineBottom + state.gap)
        wallpaper.getLocationOnScreen(position)
        val imageTop = position[1]
        val nativeBottom = if (wallpaper.bottom == state.extendedBottom) {
            state.wallpaperBottom ?: wallpaper.bottom
        } else wallpaper.bottom
        val nativeEdge = imageTop + nativeBottom - wallpaper.top
        if (nativeEdge >= target || nativeEdge < footerTop - footer.height) {
            restoreWallpaper(state)
            return
        }
        val extendedBottom = nativeBottom + target - nativeEdge
        if (wallpaper.bottom == extendedBottom && state.extendedBottom == extendedBottom) return

        // 只放开会裁掉壁纸下沿的聊天内祖先，保留输入框自身的圆角裁剪。
        for (ancestor in generateSequence(wallpaper.parent as? ViewGroup) { it.parent as? ViewGroup }) {
            if (ancestor === chat.rootView) break
            ancestor.getLocationOnScreen(position)
            val edge = position[1] + ancestor.height
            val clipsChild = ancestor.clipChildren && edge <= nativeEdge
            val clipsPadding = ancestor.clipToPadding && edge - ancestor.paddingBottom < target
            if (clipsChild || clipsPadding) {
                state.clipping.putIfAbsent(ancestor, ancestor.clipChildren to ancestor.clipToPadding)
                if (clipsChild) ancestor.clipChildren = false
                if (clipsPadding) ancestor.clipToPadding = false
            }
            if (ancestor === chat) break
        }
        state.wallpaperBottom = nativeBottom
        state.extendedBottom = extendedBottom
        wallpaper.layout(wallpaper.left, wallpaper.top, wallpaper.right, extendedBottom)
        WeLogger.i(TAG, "聊天壁纸下沿已调整 native=$nativeEdge target=$target")
    }

    private fun restoreWallpaper(state: WatchedGap) {
        val wallpaper = state.wallpaper
        val originalBottom = state.wallpaperBottom
        if (wallpaper != null && originalBottom != null && wallpaper.bottom == state.extendedBottom) {
            wallpaper.layout(wallpaper.left, wallpaper.top, wallpaper.right, originalBottom)
        }
        for ((ancestor, clipping) in state.clipping) {
            ancestor.clipChildren = clipping.first
            ancestor.clipToPadding = clipping.second
        }
        state.clipping.clear()
        state.wallpaperBottom = null
        state.extendedBottom = null
    }

    private fun watchBottomGap(footer: ChatFooter) {
        if (watchedGap.containsKey(footer) || !footer.isAttachedToWindow) return
        val observer = footer.viewTreeObserver
        if (!observer.isAlive) return

        val state = WatchedGap(observer)
        state.preDraw = ViewTreeObserver.OnPreDrawListener {
            if (footer.isAttachedToWindow) {
                applySideMargins(footer)
                if (!footer.clipToOutline) applyDrawingStyle(footer)
                updateFloatingBounds(footer, state)
            }
            true
        }
        state.onLayout = View.OnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            // 父布局重新写入了纵向坐标，下一次绘制时从新坐标应用间距。
            if (top != oldTop || bottom != oldBottom) state.gap = 0
        }
        observer.addOnPreDrawListener(state.preDraw)
        footer.addOnLayoutChangeListener(state.onLayout)
        watchedGap[footer] = state
    }

    private fun unwatchBottomGap(footer: ChatFooter) {
        val state = watchedGap.remove(footer) ?: return
        if (state.observer.isAlive) state.observer.removeOnPreDrawListener(state.preDraw)
        footer.removeOnLayoutChangeListener(state.onLayout)
        restoreWallpaper(state)
        if (state.gap != 0) footer.offsetTopAndBottom(state.gap)
    }

    /** 设置页改完后立即对当前还活着的输入框生效，不用退出聊天页。 */
    private fun reapplyToLiveFooters() {
        watchedGap.toList().forEach { (footer, state) ->
            if (!footer.isAttachedToWindow) return@forEach
            applyDrawingStyle(footer)
            applySideMargins(footer)
            updateFloatingBounds(footer, state)
        }
    }

    /** Walks the view hierarchy of [activity] to find the ChatFooter instance. */
    private fun findChatFooter(activity: Activity): ChatFooter? {
        val root = activity.window?.decorView ?: return null
        return findChatFooterInView(root)
    }

    private fun findChatFooterInView(view: View): ChatFooter? {
        if (view is ChatFooter) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val result = findChatFooterInView(view.getChildAt(i))
                if (result != null) return result
            }
        }
        return null
    }

    override fun onClick(context: ComponentActivity) {
        showComposeDialog(context) {
            var cornerInput by remember { mutableFloatStateOf(cornerRadiusDp.toFloat()) }
            var sideInput by remember { mutableFloatStateOf(sideMarginDp.toFloat()) }
            var gapInput by remember { mutableFloatStateOf(bottomGapDp.toFloat()) }
            var elevInput by remember { mutableFloatStateOf(elevationDp.toFloat()) }

            AlertDialogContent(
                title = { Text("悬浮输入框") },
                text = {
                    DefaultColumn {
                        ListItem(
                            headlineContent = { Text("圆角半径: ${cornerInput.roundToInt()} dp") },
                            supportingContent = {
                                Slider(
                                    value = cornerInput,
                                    onValueChange = { cornerInput = it },
                                    valueRange = MIN_CORNER_RADIUS.toFloat()..MAX_CORNER_RADIUS.toFloat(),
                                    steps = MAX_CORNER_RADIUS - MIN_CORNER_RADIUS - 1
                                )
                            }
                        )
                        ListItem(
                            headlineContent = { Text("侧边距: ${sideInput.roundToInt()} dp") },
                            supportingContent = {
                                Slider(
                                    value = sideInput,
                                    onValueChange = { sideInput = it },
                                    valueRange = MIN_SIDE_MARGIN.toFloat()..MAX_SIDE_MARGIN.toFloat(),
                                    steps = MAX_SIDE_MARGIN - MIN_SIDE_MARGIN - 1
                                )
                            }
                        )
                        ListItem(
                            headlineContent = { Text("底部间距: ${gapInput.roundToInt()} dp") },
                            supportingContent = {
                                Slider(
                                    value = gapInput,
                                    onValueChange = { gapInput = it },
                                    valueRange = MIN_BOTTOM_GAP.toFloat()..MAX_BOTTOM_GAP.toFloat(),
                                    steps = MAX_BOTTOM_GAP - MIN_BOTTOM_GAP - 1
                                )
                            }
                        )
                        ListItem(
                            headlineContent = { Text("阴影强度: ${elevInput.roundToInt()} dp") },
                            supportingContent = {
                                Slider(
                                    value = elevInput,
                                    onValueChange = { elevInput = it },
                                    valueRange = MIN_ELEVATION.toFloat()..MAX_ELEVATION.toFloat(),
                                    steps = MAX_ELEVATION - MIN_ELEVATION - 1
                                )
                            }
                        )
                    }
                },
                dismissButton = { TextButton(onDismiss) { Text("取消") } },
                confirmButton = {
                    Button(onClick = {
                        cornerRadiusDp = cornerInput.roundToInt()
                        sideMarginDp = sideInput.roundToInt()
                        bottomGapDp = gapInput.roundToInt()
                        elevationDp = elevInput.roundToInt()
                        reapplyToLiveFooters()
                        onDismiss()
                    }) { Text("确定") }
                }
            )
        }
    }
}
