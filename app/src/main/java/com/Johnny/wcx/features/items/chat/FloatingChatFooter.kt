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
import com.Johnny.wcx.features.core.ClickableFeature
import com.Johnny.wcx.features.core.Feature
import com.Johnny.wcx.features.items.chat.FloatingChatFooter.bottomGapDp
import com.Johnny.wcx.preferences.WePrefs.Companion.prefOption
import com.Johnny.wcx.ui.content.AlertDialogContent
import com.Johnny.wcx.ui.content.Button
import com.Johnny.wcx.ui.content.DefaultColumn
import com.Johnny.wcx.ui.content.TextButton
import com.Johnny.wcx.ui.utils.showComposeDialog
import com.Johnny.wcx.utils.WeLogger
import kotlin.math.roundToInt

@Feature(
    name = "悬浮输入框",
    categories = ["聊天"],
    description = "将聊天输入框改为悬浮卡片形式, 带有圆角、阴影和侧边距"
)
object FloatingChatFooter : ClickableFeature(), IResolveDex {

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
     * 我们最后一次写进 `ChatFooter.translationY` 的值（px），NaN 表示还没写过。
     *
     * 这个值用来「认出自己」：ChatFooter 的 translationY 不是模块独占的属性 —— 微信自己
     * 也会用它做表情面板展开、键盘避让的位移动画。只要当前值不等于这里记录的值，就说明
     * 「微信刚写了新值」，此时以微信的值为基准再减掉 gap（叠加），而不是直接覆盖，
     * 这样微信的整段动画都会被平移 gap，不会出现「收键盘时先落到底、再被顶上来」的跳动。
     */
    @Volatile
    private var appliedShift = Float.NaN

    /** 上次实际叠上去的 gap（px，浮点：静止态->升起的过渡段是渐变的），-1 表示还没施加过。
     *  用它把「微信原本写的基准」反推出来。 */
    @Volatile
    private var appliedGapPx = -1f

    /**
     * 已经装过监视器的 footer → 装它的那个 ViewTreeObserver + listener。
     *
     * 必须把 observer 一起存下来：footer detach 之后再调 `view.getViewTreeObserver()`
     * 拿到的是一个新的「游离」observer，往里 remove 摘不掉原来那个窗口上的 listener。
     */
    private class FooterWatch(
        val observer: ViewTreeObserver,
        val listener: ViewTreeObserver.OnPreDrawListener,
    )

    private val watchedFooters: MutableMap<ChatFooter, FooterWatch> =
        java.util.Collections.synchronizedMap(java.util.WeakHashMap<ChatFooter, FooterWatch>())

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
                                    // 构造期就把 4dp 缝写上，别等到 attach：attach 之后窗口往往已经
                                    // 画出首帧，缝晚一帧落位，观感就是「进会话时输入框被顶一下」。
                                    // translationY 是 View 自身属性，不依赖父容器与布局参数，此时写是安全的。
                                    syncBottomGap(it)
                                    WeLogger.i(
                                        TAG,
                                        "footer ctor: shown=${it.isShown} size=${it.width}x${it.height} " +
                                            "ty=${it.translationY} attached=${it.isAttachedToWindow} laidOut=${it.isLaidOut}",
                                    )
                                }
                            }
                        },
                    )
                }
            }
        }.onFailure { com.Johnny.wcx.utils.WeLogger.w(TAG, "挂 ChatFooter 构造器失败", it) }
        WeLogger.i(TAG, "ChatFooter 构造器钩子已挂：${ChatFooter::class.java.declaredConstructors.size} 个构造器")

        // Side margins must wait until onAttachedToWindow: LayoutParams is set by the parent
        // ViewGroup (ChattingScrollLayout) when it calls addView(), which happens after the
        // constructor returns. It is guaranteed to be non-null by the time the view attaches.
        // 同时在这里装上「底部间距 + 裁剪」的每帧监视（构造期拿不到真实的 ViewTreeObserver）。
        runCatching {
            reflekt.firstMethod { name = "onAttachedToWindow" }.hookAfter {
                val footer = thisObject as ChatFooter
                WeLogger.i(
                    TAG,
                    "footer attach: shown=${footer.isShown} size=${footer.width}x${footer.height} " +
                        "ty=${footer.translationY} gapDp=$bottomGapDp laidOut=${footer.isLaidOut} " +
                        "lp=${(footer.layoutParams as? ViewGroup.MarginLayoutParams)?.let { "${it.leftMargin}/${it.rightMargin}" }}",
                )
                applySideMargins(footer)
                syncBottomGap(footer)
                watchBottomGap(footer)
                traceFooterTransition(footer)
            }
        }.onFailure { com.Johnny.wcx.utils.WeLogger.w(TAG, "挂 onAttachedToWindow 失败", it) }

        // 离开聊天页时把每帧监视摘掉：否则 listener 会留在窗口的 ViewTreeObserver 上，
        // 在 footer 已经脱离布局、height 变成 0 的后续帧里继续跑 —— 这正是闪退的来源。
        runCatching {
            reflekt.firstMethod { name = "onDetachedFromWindow" }.hookAfter {
                val footer = thisObject as ChatFooter
                unwatchBottomGap(footer)
            }
        }.onFailure { com.Johnny.wcx.utils.WeLogger.w(TAG, "挂 onDetachedFromWindow 失败", it) }

        // Notification jump (and other non-standard entry paths) can bypass the normal
        // ChatFooter creation lifecycle. Re-check on every ChattingUI.onResume and re-apply
        // the floating style if the footer exists but hasn't been styled yet.
        runCatching {
        ChattingUI::class.reflekt().firstMethod { name = "onResume" }.hookAfter {
            val activity = thisObject as? ChattingUI ?: return@hookAfter
            val footer = findChatFooter(activity) ?: return@hookAfter
            applyDrawingStyle(footer)
            applySideMargins(footer)
            syncBottomGap(footer)
        }
        }.onFailure { com.Johnny.wcx.utils.WeLogger.w(TAG, "挂 ChattingUI.onResume 失败", it) }
    }

    /** Sets the outline provider, corner clipping, and elevation — all drawing properties
     *  that don't require LayoutParams. Safe to call from the constructor hook. */
    private fun applyDrawingStyle(footer: ChatFooter) {
        val density = footer.resources.displayMetrics.density
        // 画一次读取一次 MMKV 不行（getOutline 每帧都调用），这里先把 dp 换算成像素快照。
        val radiusPx = cornerRadiusDp * density

        footer.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val width = view.width.coerceAtLeast(1)
                try {
                    val height = view.height
                    // height == 0 表示这一帧还没有布局（新建未测量、切页时被收回）。
                    // 此时 parent 往往已有高度，旧写法 (parent.height - top).coerceIn(1, view.height)
                    // 会构造出 1..0 的空区间，抛 IllegalArgumentException 把整个微信进程带崩。
                    if (height <= 0) {
                        outline.setRoundRect(0, 0, width, 1, radiusPx)
                        return
                    }
                    val parent = view.parent as? View
                    // 微信自己的位移（表情面板展开 / 键盘避让）只要出现，就一点都不裁：
                    // 面板本来就从 footer 的「屏幕外那段」滑进来，裁一刀正好把它裁没
                    // —— 点 + 号弹不出面板就是这么来的。
                    val weChatShift = -view.translationY - appliedGapPx
                    // 键盘抬起时微信同样用 translationY 把 footer 抬到键盘上方，但面板区是空白的。
                    // 这时若按全高绘制，面板白底会把底部缝隙填满、把底部圆角推到屏幕外切成直角
                    // （就是"开键盘后卡片贴住键盘"的观感）。所以用 IME inset 区分"键盘"与"表情面板"：
                    // 键盘态继续只画输入行高度（保住缝隙和下方圆角），面板态照旧不裁（保住面板）。
                    val imeUp = isImeVisible(view)
                    val clipped = !(parent == null || parent.height <= 0) &&
                        (imeUp || weChatShift <= 1f)
                    val visibleBottom = if (!clipped) {
                        // 面板态（表情/加号）：微信把整块 footer 抬进屏幕，位移量由它自己算，
                        // 我们的 gap 已经叠加在 translationY 上，底边因此天然高出父容器底 gapPx。
                        // 这里若再按 (height - gap) 裁一刀，缝会被算两遍 —— diag#3 实测
                        // transY=-981（微信基准 -971）、visibleBottom=1114，屏幕上缝变成 20px，
                        // 且面板最底下那 10px（图标行）被切掉。所以面板态一律不裁（= height），
                        // 与上游和知友版一致。
                        height
                    } else {
                        // 面板收起、只有我们自己的抬升：裁掉屏幕外那段面板区，
                        // 底部缝隙才不会被面板白底填住。用 view.top（不含 translation）算，
                        // 抬升多少就正好露出多少。
                        (parent!!.height - view.top).coerceIn(1, height)
                    }
                    outline.setRoundRect(0, 0, width, visibleBottom, radiusPx)
                } catch (t: Throwable) {
                    // getOutline 是在 performTraversals 里被同步调用的，这里抛任何异常都等于
                    // 直接杀微信。兜底画 1px 轮廓（等于不裁），下一帧再算正确值。
                    runCatching { outline.setRoundRect(0, 0, width, 1, 0f) }
                }
            }
        }
        footer.clipToOutline = true
        footer.elevation = elevationDp * density
        WeLogger.d(
            TAG,
            "applied drawing style: corner=${cornerRadiusDp}dp elev=${elevationDp}dp bottomGap=${bottomGapDp}dp",
        )
    }

    /** Applies left/right margins so the footer appears as a floating card inset from the
     *  screen edges. Called from onAttachedToWindow where LayoutParams is guaranteed non-null. */
    private fun applySideMargins(footer: ChatFooter) {
        val lp = footer.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        val sideMarginPx = (sideMarginDp * footer.resources.displayMetrics.density).toInt()
        // 值没变就不要 requestLayout：ChattingUI.onResume 每次都会重跑这里，
        // 在转场帧里平白多一次布局，也是「被顶一下」的来源之一。
        if (lp.leftMargin == sideMarginPx && lp.rightMargin == sideMarginPx) return
        val oldL = lp.leftMargin
        val oldR = lp.rightMargin
        lp.leftMargin = sideMarginPx
        lp.rightMargin = sideMarginPx
        footer.requestLayout()
        WeLogger.i(
            TAG,
            "applied side margins: $oldL/$oldR -> $sideMarginPx, shown=${footer.isShown} " +
                "size=${footer.width}x${footer.height} ty=${footer.translationY}",
        )
    }

    /** 诊断+修复共用：当前窗口是否正在显示输入法（API 30 以下拿不到，返回 false 走旧逻辑）。 */
    private fun isImeVisible(view: View): Boolean {
        if (android.os.Build.VERSION.SDK_INT < 30) return false
        val insets = view.rootWindowInsets ?: return false
        return try {
            insets.isVisible(android.view.WindowInsets.Type.ime())
        } catch (t: Throwable) {
            false
        }
    }

    /** 浮点位移比较：RenderNode 往返可能有极小误差，用 0.5px 容差避免每帧反复重写。 */
    private fun sameShift(a: Float, b: Float): Boolean =
        a == b || (a.isFinite() && b.isFinite() && kotlin.math.abs(a - b) < 0.5f)

    /**
     * 底部间距：把整只输入栏抬起来 —— 但**叠加在微信自己的位移之上**，不是覆盖它。
     *
     * `ChatFooter.translationY` 同时被微信用于「表情/功能面板展开」和「键盘避让」的位移动画。
     * 所以不能写死 `translationY = -gap`：
     *  · 面板要往上推 panelH 才能露出来，覆盖掉它 → 点 + 号没反应；
     *  · 键盘收起时微信把它归零，覆盖/等待都会让输入栏先落到屏幕底，再由我们顶起来
     *    —— 视觉上就是「从底部弹上来」。
     *
     * 正确做法：分辨「这个值是谁写的」。只要当前值 ≠ 我们上次写的值，就认为微信刚写过，
     * 用它当基准再减 gap（每帧跟随），微信的整段动画因此被整体平移 gap，不会有跳变：
     *     base = current（微信写的） 或 current + 上次的 gap（只是参数变了）
     *     translationY = base − gap
     */
    private fun syncBottomGap(footer: ChatFooter) {
        val gapPx = (bottomGapDp * footer.resources.displayMetrics.density).toInt()
        val current = footer.translationY
        val lastApplied = appliedShift

        // 反推微信基准：值还是我们上次写的，就把上次叠上去的 gap 加回去；否则当前值就是它写的。
        val base = if (sameShift(current, lastApplied) && appliedGapPx >= 0f) {
            current + appliedGapPx
        } else {
            current
        }

        // gap 在任何状态下都只叠一次 —— 它就是设置里的「底部间距」，也是底部圆角能被看见的原因。
        // diag#4 实测：面板打开时微信用布局把 footer 顶上来（translationY 仍是 -10），若这里把 gap
        // 归零，输入框会贴着键盘/面板、底部圆角被屏幕边缘吃掉，观感就是「没有缝隙、没有圆角」。
        // diag#3 的问题是同一份缝被算了两次（位移叠一次 + 轮廓再裁一次），不是 gap 本身该去掉。
        val eff = gapPx.toFloat()
        val target = base - eff

        if (sameShift(target, current) && sameShift(eff, appliedGapPx)) return

        footer.translationY = target
        appliedShift = target
        appliedGapPx = eff
        // outline 有缓存，位移变了必须显式失效，否则裁剪线还停在上一帧的位置
        footer.invalidateOutline()
        if (lastApplied.isNaN() || kotlin.math.abs(target - lastApplied) > 1f) {
            WeLogger.i(TAG, "sync bottom gap: base=$base -> $target (gap=${bottomGapDp}dp)")
        }
    }

    /**
     * 每帧盯住 `translationY`：
     *  - 微信把位移归零之后（键盘收起、面板收起）立刻把 gap 补回去；
     *  - 位移一旦变化就让 outline 失效，裁剪线跟着面板重新算，
     *    否则面板展开时会被上一帧的裁剪线切掉。
     *
     * 只读几个字段，开销可以忽略；装在 onAttachedToWindow，避免构造期拿到临时
     * ViewTreeObserver（attach 时会被换掉，listener 随之丢失）。
     */
    /**
     * attach 之后逐帧采样 footer 与父容器的几何。
     *
     * 用户实测「从文件夹进会话时，悬浮输入框被从下面顶上来一点，整个背景也跟着上来」，
     * 而 v352 的 attach 日志显示当时 `laidOut=false` —— 说明缝是首帧之前写好的，
     * 那位移只能发生在首帧之后的 relayout 或动画里。只采样，不改几何。
     */
    private fun traceFooterTransition(footer: ChatFooter) {
        val observer = footer.viewTreeObserver
        if (!observer.isAlive) return
        var frame = 0
        var waited = 0
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                // v353 采到的是「预加载实例」：连续 24 帧 h=0、laidOut=false，等于白采。
                // 微信会同时建多个 ChatFooter，只有已显示且已布局的那个才是屏幕上看到的。
                if (!footer.isShown || footer.height == 0) {
                    waited++
                    if (waited > 60) {
                        if (observer.isAlive) observer.removeOnPreDrawListener(this)
                        WeLogger.i(TAG, "footer trace: 60 帧内没有等到可见实例，放弃")
                    }
                    return true
                }
                if (frame >= 24 || !observer.isAlive) {
                    if (observer.isAlive) observer.removeOnPreDrawListener(this)
                    return true
                }
                runCatching {
                    val parent = footer.parent as? View
                    WeLogger.i(
                        TAG,
                        "footer trace[$frame]: top=${footer.top} h=${footer.height} ty=${footer.translationY} " +
                            "laidOut=${footer.isLaidOut} parentTop=${parent?.top} parentH=${parent?.height} " +
                            "parentPb=${(parent as? ViewGroup)?.paddingBottom} parentTy=${parent?.translationY}"
                    )
                }
                frame++
                return true
            }
        }
        observer.addOnPreDrawListener(listener)
    }

    private fun watchBottomGap(footer: ChatFooter) {
        if (watchedFooters.containsKey(footer)) return
        footer.addOnLayoutChangeListener { view, _, _, _, _, _, _, _, _ ->
            if (view is ChatFooter) {
                syncBottomGap(view)
                // 面板若是通过「重新布局」把自己摆进屏幕（而不是位移动画），
                // 裁剪线也会跟着变 —— 这里必须刷新，否则面板被上一帧的线切掉。
                view.invalidateOutline()
                // 自愈：attach 时窗口还没 attach，viewTreeObserver 不是 alive，
                // 跟随器就装不上（之后没有任何重装路径），微信再改 translationY 也没人纠正。
                // 这里幂等补装一次；已装过时 watchedFooters 命中，直接返回。
                watchBottomGap(view)
            }
        }
        val observer = footer.viewTreeObserver
        if (!observer.isAlive) return
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            private var lastShift = Float.NaN
            override fun onPreDraw(): Boolean {
                // 只有「微信刚写了新位移」时才需要跟随（含键盘/面板动画的每一帧）。
                // 平时值等于我们自己写的那个，直接跳过，不读 MMKV、不产生 IO。
                if (!sameShift(footer.translationY, appliedShift)) syncBottomGap(footer)
                val shift = footer.translationY
                if (shift != lastShift) {
                    lastShift = shift
                    footer.invalidateOutline()
                }
                return true
            }
        }
        observer.addOnPreDrawListener(listener)
        watchedFooters[footer] = FooterWatch(observer, listener)
    }

    /** 摘掉 [watchBottomGap] 装的监听。footer detach 时必须调用，否则窗口上会一直留着一个
     *  盯着已失效 footer 的回调（并把它钉在内存里）。 */
    private fun unwatchBottomGap(footer: ChatFooter) {
        val watch = watchedFooters.remove(footer) ?: return
        if (watch.observer.isAlive) watch.observer.removeOnPreDrawListener(watch.listener)
    }

    /** 设置页点「确定」后立刻应用到已经存在的输入栏，不用退出聊天页重进。 */
    private fun reapplyToLiveFooters() {
        runCatching {
            val atClass = Class.forName("android.app.ActivityThread")
            val at = atClass.getDeclaredMethod("currentActivityThread").invoke(null)
            val field = atClass.getDeclaredField("mActivities").apply { isAccessible = true }
            val activities = field.get(at) as? Map<*, *> ?: return
            for (record in activities.values) {
                val activity = record?.javaClass?.getDeclaredField("activity")
                    ?.apply { isAccessible = true }
                    ?.get(record) as? Activity ?: continue
                val footer = findChatFooter(activity) ?: continue
                applyDrawingStyle(footer)
                applySideMargins(footer)
                // 参数变了：把我们上次写的值替换成新值（当前值若被微信占用则等它归零后生效）
                syncBottomGap(footer)
                WeLogger.d(TAG, "re-applied floating style to live footer")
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
