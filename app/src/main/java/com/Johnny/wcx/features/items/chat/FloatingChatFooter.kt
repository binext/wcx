package com.Johnny.wcx.features.items.chat

import android.app.Activity
import android.graphics.Outline
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import androidx.activity.ComponentActivity
import androidx.compose.material3.ListItem
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.tencent.mm.pluginsdk.ui.chat.ChatFooter
import com.tencent.mm.ui.chatting.ChattingUI
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import dev.ujhhgtg.reflekt.reflekt
import com.Johnny.wcx.dexkit.abc.IResolveDex
import com.Johnny.wcx.dexkit.dsl.dexMethod
import com.Johnny.wcx.features.core.ClickableFeature
import com.Johnny.wcx.features.core.Feature
import com.Johnny.wcx.features.core.ILateAttach
import com.Johnny.wcx.features.items.chat.FloatingChatFooter.bottomGapDp
import com.Johnny.wcx.preferences.WePrefs.Companion.prefOption
import com.Johnny.wcx.ui.content.AlertDialogContent
import com.Johnny.wcx.ui.content.Button
import com.Johnny.wcx.ui.content.DefaultColumn
import com.Johnny.wcx.ui.content.TextButton
import com.Johnny.wcx.ui.utils.showComposeDialog
import com.Johnny.wcx.utils.WeLogger
import com.Johnny.wcx.utils.android.getTopMostActivity
import com.Johnny.wcx.utils.android.constructor
import kotlin.math.roundToInt

@Feature(
    name = "悬浮输入框",
    categories = ["聊天"],
    description = "将聊天输入框改为悬浮卡片形式, 带有圆角、阴影和侧边距"
)
object FloatingChatFooter : ClickableFeature(), IResolveDex, ILateAttach {

    private const val TAG = "FloatingChatFooter"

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

    /**
     * Locates ChatFooter.refreshBottomHeight() by the unique log string WeChat emits at the
     * start of the method. The intentional typo "keyborPx" is WeChat's own, copied faithfully.
     */
    private val methodRefreshBottomHeight by dexMethod {
        searchPackages("com.tencent.mm.pluginsdk.ui.chat")
        matcher {
            usingEqStrings("MicroMsg.ChatFooter", "[refreshBottomHeight] keyborPx:%d")
        }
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
                                (param.thisObject as? ChatFooter)?.let {
                                    applyDrawingStyle(it)
                                    // 构造期就把缝写上，别等 attach：attach 之后窗口往往已画出首帧，
                                    // 缝晚一帧落位，观感就是「进会话时输入框被顶一下」。
                                    // translationY 是 View 自身属性，不依赖父容器与布局参数，此时写安全。
                                    applyBottomGap(it)
                                    watchBottomGap(it)
                                }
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
                // attach 是第一个「一定有人调、且 observer 已 alive」的时机：构造期挂逐帧监听
                // 会因 observer 未 alive 抛异常被 runCatching 吞掉，首帧就再没人平移了。
                watchBottomGap(footer)
            }
        }.onFailure { com.Johnny.wcx.utils.WeLogger.w(TAG, "挂 onAttachedToWindow 失败", it) }

        // Shift the footer upward after WeChat writes its negative bottomMargin so the
        // rounded bottom corners clear the keyboard edge
        runCatching {
            methodRefreshBottomHeight.hookAfter {
                applyBottomGap(thisObject as ChatFooter)
            }
        }.onFailure { com.Johnny.wcx.utils.WeLogger.w(TAG, "挂 refreshBottomHeight 失败", it) }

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
     * ChatFooter 可能先于我们的 hook 建好 —— 构造器 / attach / refreshBottomHeight
     * 三个 hook 全部错过，悬浮样式就一直不生效。这里对当前已存在的 ChatFooter
     * 补一次完整应用（不在聊天页时 findChatFooter 返回 null，无害）。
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
                val width = view.width.coerceAtLeast(1)
                try {
                    val height = view.height
                    // height == 0：这一帧还没布局（新建未测量、切页时被收回）。
                    // 此时不能让 (parent.height - top).coerceIn(1, view.height) 构造出 1..0 的空区间，
                    // 会抛 IllegalArgumentException 把微信带走 —— 兜底画 1px。
                    if (height <= 0) {
                        outline.setRoundRect(0, 0, width, 1, radiusPx)
                        return
                    }
                    val parent = view.parent as? View
                    // 微信自己的位移（表情面板展开 / 键盘避让）一旦出现：
                    //  · 表情/加号面板是从 footer 的「屏幕外那段」滑进来的，裁一刀正好把它裁没（点 + 号没反应）；
                    //  · 键盘抬起时面板区是空白的，此时若按全高画，白底会把底部缝隙填满、
                    //    底部圆角推到屏幕外切成直角（观感就是「没缝、直角、贴着键盘」）。
                    // 所以用 IME inset 区分「键盘」与「表情面板」：键盘态只画输入行高度，
                    // 面板态不裁。
                    val weChatShift = -view.translationY - ((view as? ChatFooter)?.let { appliedGap[it] } ?: 0f)
                    val imeUp = isImeVisible(view)
                    val clipped = !(parent == null || parent.height <= 0) &&
                        (imeUp || weChatShift <= 1f)
                    val visibleBottom = if (!clipped) {
                        // 面板态：位移由微信自己算，我们的 gap 已叠加在 translationY 上，
                        // 底边天然高出父容器底 gapPx；这里再按 (height - gap) 裁会把缝算两遍。
                        height
                    } else {
                        // 面板收起 / 键盘态：裁掉屏幕外那段面板区，底部缝隙才不会被面板白底填住。
                        // 用 view.top（不含 translation）算，抬升多少就正好露出多少。
                        (parent!!.height - view.top).coerceIn(1, height)
                    }
                    outline.setRoundRect(0, 0, width, visibleBottom, radiusPx)
                } catch (t: Throwable) {
                    // getOutline 在 performTraversals 里同步调用，抛异常等于杀微信。
                    // 兜底画 1px（等于不裁），下一帧再算。
                    runCatching { outline.setRoundRect(0, 0, width, 1, 0f) }
                }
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
        lp.leftMargin = sideMarginPx
        lp.rightMargin = sideMarginPx
        footer.requestLayout()
        WeLogger.d(TAG, "applied side margins: side=${sideMarginDp}dp")
    }

    /** footer → 我们上一次写进去的 translationY（用来区分「微信改过」和「还是我们写的」）。 */
    private val appliedShift = java.util.WeakHashMap<ChatFooter, Float>()

    /** footer → 上一次用掉的 gap 像素，用于把 translationY 还原成微信的基准值。 */
    private val appliedGap = java.util.WeakHashMap<ChatFooter, Float>()

    /** footer → 已挂的逐帧监听。observer 必须一起存：footer detach 后 getViewTreeObserver() 拿到的是游离对象，摘不掉。 */
    private class WatchedGap(
        val observer: ViewTreeObserver,
        val preDraw: ViewTreeObserver.OnPreDrawListener,
        val onLayout: View.OnLayoutChangeListener,
    )

    private val watchedGap = java.util.WeakHashMap<ChatFooter, WatchedGap>()

    private fun gapPx(footer: ChatFooter): Float =
        bottomGapDp * footer.resources.displayMetrics.density

    /** 浮点位移比较：RenderNode 往返可能有极小误差，用 0.5px 容差避免每帧反复重写。 */
    private fun sameShift(a: Float, b: Float): Boolean =
        a == b || (a.isFinite() && b.isFinite() && kotlin.math.abs(a - b) < 0.5f)

    /**
     * 悬浮间距：用渲染层平移（translationY），不改 bottomMargin。
     *
     * bottomMargin 参与父容器测量，父容器会为它让出空间，露出来的是父容器背景，看起来只是
     * 「底下空一条」；translationY 只是绘制偏移，底下的聊天内容能从间隙透出来，才是真浮起。
     *
     * translationY 同时被微信用于表情面板展开和键盘避让，所以不能写死：
     * - 当前值仍等于我们上次写的值（微信没动过）→ 先还原基准（加回上次的 gap）
     * - 当前值变了（微信在动）→ 直接用当前值当新基准
     * 每帧按这个规则跟随，微信整段动画会整体平移，不会跳变。
     */
    private fun applyBottomGap(footer: ChatFooter) {
        runCatching {
            val gap = gapPx(footer)
            val current = footer.translationY
            val lastShift = appliedShift[footer]
            val base = if (lastShift != null && sameShift(current, lastShift)) {
                current + (appliedGap[footer] ?: 0f)
            } else {
                current
            }
            if (gap <= 0f && lastShift == null) return
            val target = base - gap
            appliedShift[footer] = target
            appliedGap[footer] = gap
            if (!sameShift(footer.translationY, target)) {
                footer.translationY = target
                // outline 有缓存：位移变了必须显式失效，否则圆角裁剪线还停在上一帧的位置，
                // 默认进入 / 键盘弹起时看到的就是「没圆角、没缝隙」。
                footer.invalidateOutline()
            }
        }.onFailure { WeLogger.d(TAG, "applyBottomGap failed: ${it.message}") }
    }

    /** 逐帧跟随：表情面板开合、键盘升降都是微信在改 translationY，必须每帧对齐。 */
    private fun watchBottomGap(footer: ChatFooter) {
        if (watchedGap.containsKey(footer)) {
            applyBottomGap(footer)
            return
        }
        // 未 attach 时 getViewTreeObserver() 拿到的是游离对象，addOnPreDrawListener 会直接抛；
        // 必须先等 attach（View.post 在未 attach 时会排队，attach 后自动执行）。
        if (!footer.isAttachedToWindow || !footer.viewTreeObserver.isAlive) {
            footer.post { watchBottomGap(footer) }
            return
        }
        runCatching {
            val observer = footer.viewTreeObserver
            val preDraw = ViewTreeObserver.OnPreDrawListener {
                if (footer.isAttachedToWindow) applyBottomGap(footer)
                true
            }
            val onLayout = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                applyBottomGap(footer)
            }
            observer.addOnPreDrawListener(preDraw)
            footer.addOnLayoutChangeListener(onLayout)
            watchedGap[footer] = WatchedGap(observer, preDraw, onLayout)
            applyBottomGap(footer)
        }.onFailure { WeLogger.w(TAG, "watchBottomGap failed", it) }
    }

    private fun unwatchBottomGap(footer: ChatFooter) {
        runCatching {
            val w = watchedGap.remove(footer) ?: return
            if (w.observer.isAlive) w.observer.removeOnPreDrawListener(w.preDraw)
            footer.removeOnLayoutChangeListener(w.onLayout)
            appliedShift.remove(footer)
            appliedGap.remove(footer)
        }
    }

    /** 设置页改完后立即对当前还活着的输入框生效，不用退出聊天页。 */
    private fun reapplyToLiveFooters() {
        runCatching {
            appliedShift.keys.toList().forEach { footer ->
                if (!footer.isAttachedToWindow) return@forEach
                applySideMargins(footer)
                applyBottomGap(footer)
            }
        }.onFailure { WeLogger.w(TAG, "reapplyToLiveFooters failed", it) }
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
