package com.Johnny.wcx.features.items.system

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.ujhhgtg.reflekt.utils.createInstance
import com.Johnny.wcx.dexkit.abc.IResolveDex
import com.Johnny.wcx.dexkit.dsl.dexClass
import com.Johnny.wcx.dexkit.dsl.dexMethod
import com.Johnny.wcx.features.core.Feature
import com.Johnny.wcx.features.api.core.WeApi
import com.Johnny.wcx.features.api.core.WeDatabaseApi
import com.Johnny.wcx.features.api.net.WeNetSceneApi
import com.Johnny.wcx.features.core.ClickableFeature
import com.Johnny.wcx.preferences.WePrefs.Companion.prefOption
import com.Johnny.wcx.ui.content.AlertDialogContent
import com.Johnny.wcx.ui.content.Button
import com.Johnny.wcx.ui.content.DefaultColumn
import com.Johnny.wcx.ui.content.TextButton
import com.Johnny.wcx.ui.utils.showComposeDialog
import com.Johnny.wcx.utils.WeLogger
import com.Johnny.wcx.utils.android.showToast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import kotlin.random.Random

/**
 * 微信运动「一键点赞」。
 *
 * 定位思路（8.0.80 已验证，详见交付目录 ANCHORS.md）：
 * - 微信运动排行榜页面 = `com.tencent.mm.plugin.exdevice.ui.ExdeviceRankInfoUI`
 *   （自身日志 tag 是 `MicroMsg.Sport.ExdeviceRankInfoUI`；`onCreate` 里还会打
 *   `getWeRunTargetListFromServer`，两个串唯一命中该 Activity 的 onCreate）。
 * - 点赞请求 = `z92.r`，构造器 `(String username, String app_username, int state, String rank_id)`，
 *   URI `/cgi-bin/mmbiz-bin/rank/addlike`（全 dex 唯一）。`state` 语义来自
 *   `ExdeviceRankInfoUI.K7(String,int)` 的调用点：1 = 点赞（likecount+1，播放爱心动画），
 *   0 = 取消点赞。**本功能永远只传 1**，绝不传 0，避免误取消。
 * - 好友步数列表 = 主库表 `HardDeviceRankInfo`
 *   （列：rankID / appusername / username / ranknum / score / likecount / selfLikeState；
 *   `selfLikeState`：0 = 未点赞，1 = 已点赞，2 = 加载中，默认 3）。
 *
 * 安全设计：
 * - 串行发送：一条点赞请求收到 `onGYNetEnd` 之后才发下一条（微信 NetSceneQueue 对同类型
 *   任务有 forbid 机制，并发发会被静默丢弃），每条之间再插入 300~800ms 随机间隔。
 * - 只处理 `selfLikeState == 0` 的行，且只发「点赞」不发送「取消点赞」，即使语义判定失误
 *   也不会把已点赞的好友取消掉。
 * - 所有 Dex 锚点 `allowFailure = true`，定位失败时功能降级：设置页显示「当前版本不可用」
 *   并写日志，不会抛异常拖挂其他功能。
 */
@Feature(
    name = "微信运动一键点赞",
    categories = ["系统与隐私"],
    description = "在微信运动排行榜一键给全部好友点赞，或在设置页手动执行"
)
object SportLikeAll : ClickableFeature(), IResolveDex {

    private const val TAG = "SportLikeAll"

    /** 排行榜页面（微信运动）。 */
    private const val RANK_UI_TAG = "MicroMsg.Sport.ExdeviceRankInfoUI"
    private const val RANK_UI_ONCREATE_TAG = "getWeRunTargetListFromServer"

    /** 点赞 CGI（z92.r 构造器内唯一串）。 */
    private const val ADD_LIKE_URI = "/cgi-bin/mmbiz-bin/rank/addlike"

    /** 排行榜页面类名（微信 8.0.80 稳定类名），用于「没有真实入口 Intent」时按生产方参数补全构造。 */
    private const val RANK_UI_CLASS = "com.tencent.mm.plugin.exdevice.ui.ExdeviceRankInfoUI"
    private const val WX_PACKAGE = "com.tencent.mm"

    /** 榜单新鲜度门禁：超过这个分钟数就提示「可能已过期」，只做提示，不发任何网络请求。 */
    private const val STALE_MINUTES = 30L

    /** 手动刷新的节流窗口：每次跳转都会让微信新建一份 day_ 榜，所以 60 秒内只允许触发一次。 */
    private const val REFRESH_THROTTLE_MS = 60_000L

    /** 刷新轮询：每秒一次、最多 10 次（微信落库实测有 2~3 秒延迟，不能用 onResume 一次性读）。 */
    private const val REFRESH_POLL_INTERVAL_MS = 1_000L
    private const val REFRESH_POLL_MAX = 10

    /** 自启动窗口：本模块拉起页面后 5 秒内创建的页面，其 Intent 不写入缓存（避免残缺 Intent 反复复用）。 */
    private const val SELF_LAUNCH_WINDOW_MS = 5_000L

    private const val TABLE_RANK = "HardDeviceRankInfo"
    private const val STATE_NOT_LIKED = 0
    private const val STATE_LIKED = 1

    private const val SCENE_TIMEOUT_MS = 6_000L
    private const val MAX_SEND_RETRY = 2
    private const val FAB_TAG = "WCX_SPORT_LIKE_ALL_FAB"
    private const val DEFAULT_MIN_INTERVAL = "300"
    private const val DEFAULT_MAX_INTERVAL = "800"

    /** 点赞范围：全部好友 / 只点赞步数排名前 N 名。 */
    private const val SCOPE_ALL = "all"
    private const val SCOPE_TOP = "top"
    private const val DEFAULT_TOP_N = 20
    private const val MIN_TOP_N = 1
    private const val MAX_TOP_N = 300

    // ── prefs ────────────────────────────────────────────────────────────────
    private var injectFabValue by prefOption("sport_like_inject_fab", true)
    private var minIntervalValue by prefOption("sport_like_min_interval", DEFAULT_MIN_INTERVAL)
    private var maxIntervalValue by prefOption("sport_like_max_interval", DEFAULT_MAX_INTERVAL)
    private var lastRankIdValue by prefOption("sport_like_last_rank_id", "")
    private var lastAppUsernameValue by prefOption("sport_like_last_app_username", "")
    private var scopeModeValue by prefOption("sport_like_scope", SCOPE_TOP)
    private var topNValue by prefOption("sport_like_top_n", DEFAULT_TOP_N)

    // ── Dex 锚点 ─────────────────────────────────────────────────────────────
    /** 微信运动排行榜 Activity（onCreate 内两个串唯一）。 */
    private val classRankUi by dexClass(allowFailure = true) {
        matcher {
            methods {
                add {
                    name = "onCreate"
                    paramCount = 1
                    usingEqStrings(RANK_UI_TAG, RANK_UI_ONCREATE_TAG)
                }
            }
        }
    }

    /** 排行榜 Activity 的 onCreate，用于注入悬浮按钮并抓取 rank_id / app_username。 */
    private val methodRankUiOnCreate by dexMethod(allowFailure = true) {
        matcher {
            name = "onCreate"
            paramCount = 1
            usingEqStrings(RANK_UI_TAG, RANK_UI_ONCREATE_TAG)
        }
    }

    /** 点赞 NetScene：构造器内含 `/cgi-bin/mmbiz-bin/rank/addlike`。 */
    private val classAddLikeScene by dexClass(allowFailure = true) {
        matcher {
            methods {
                add {
                    name = "<init>"
                    usingEqStrings(ADD_LIKE_URI)
                }
            }
        }
    }

    /** 点赞 NetScene 的回包回调，用于串行推进与成功计数。 */
    private val methodAddLikeOnGYNetEnd by dexMethod(allowFailure = true) {
        if (classAddLikeScene.isPlaceholder) {
            matcher {
                name = "onGYNetEnd"
                usingEqStrings(ADD_LIKE_URI)
            }
        } else {
            matcher {
                declaredClass(classAddLikeScene.clazz)
                name = "onGYNetEnd"
            }
        }
    }

    // ── 运行时状态 ────────────────────────────────────────────────────────────
    private var scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    private val likeLock = Any()
    private val queue = ArrayDeque<RankRow>()
    private val retryAttempts = HashMap<String, Int>()
    @Volatile
    private var sessionActive = false
    private var inFlight: RankRow? = null
    private var successCount = 0
    private var failCount = 0
    private var watchdog: Runnable? = null

    /** 本次会话最近一次在排行页抓到的 rank_id / app_username（内存优先，其次 prefs）。 */
    @Volatile
    private var sessionRankId: String = ""

    @Volatile
    private var sessionAppUsername: String = ""

    /**
     * 最近一次打开排行榜时的原始 Intent（原样复制）。
     * 「点击跳转刷新」优先复用它——它带着微信自己凑齐的 extras（app_username / rank_id / device_type 等），
     * 比我们手搓的最小 Intent 成功率高得多；没有缓存时才退回手搓。
     */
    @Volatile
    private var lastRankUiIntent: Intent? = null

    /** 本模块最近一次 startActivity 的时刻（uptimeMillis）：5 秒内创建的页面视为「自己拉起的」，不写缓存。 */
    @Volatile
    private var selfLaunchAtUptime: Long = 0L

    /** 手动刷新的节流时间戳（内存态，重启微信即失效，够用）。 */
    @Volatile
    private var lastManualRefreshAtMillis: Long = 0L

    /** 打开排行榜的结果：只区分「启动成功」和「启动失败（异常）」。 */
    private enum class RankPageResult { OK, FAILED }

    /**
     * 本次会话实际使用的参数：来自设置页面板的当前取值，或（悬浮按钮触发时）来自已保存的 prefs。
     * 点「立即点赞」不会写 prefs（只有「保存」才落盘），所以这里必须单独持有，不能直接读 prefs。
     */
    @Volatile
    private var runScope: String = SCOPE_TOP
    @Volatile
    private var runTopN: Int = DEFAULT_TOP_N
    @Volatile
    private var runMinInterval: String = DEFAULT_MIN_INTERVAL
    @Volatile
    private var runMaxInterval: String = DEFAULT_MAX_INTERVAL

    private data class RankRow(
        val username: String,
        val rankId: String,
        val appUsername: String,
        val selfLikeState: Int,
        val likeCount: Int,
        val score: Long,
    )

    /** 一次读取得到的榜单快照：既用于设置页人数预估，也用于真正点赞时的候选筛选。 */
    private data class RankSnapshot(
        val preferRank: String,
        /** 表内最新的 `day_` 榜 rankID（没有则为空串），用来给设置页展示「最近同步」和新鲜度。 */
        val newestRankId: String,
        /** 当前榜单上的全部行（已排除自己、已按 username 去重），保持库内原始顺序。 */
        val rows: List<RankRow>,
    ) {
        val totalCount: Int get() = rows.size
        /** 未点赞人数。0 = 未点赞（与 STATE_NOT_LIKED 同值，这里用字面量避免嵌套类依赖外部常量）。 */
        val unlikedCount: Int get() = rows.count { it.selfLikeState == 0 }

        /** 榜单同步时间（`day_` 后缀的 epoch 秒/毫秒），解析不出就是 null。 */
        val syncedAtMillis: Long? get() = rankMillis(newestRankId.ifBlank { preferRank })

        /** 距现在多少分钟；解析不出返回 null（此时不做门禁，只记日志）。 */
        fun ageMinutes(now: Long = System.currentTimeMillis()): Long? =
            syncedAtMillis?.let { ((now - it) / 60_000L).coerceAtLeast(0L) }

        /**
         * 前 N 名的候选：先按步数降序取前 N 名（微信排行榜自身就是 `order by score desc`），
         * 再筛出未点赞的——前 N 名里已点赞的跳过，不向后补位。
         */
        fun unlikedInTop(n: Int): List<RankRow> =
            rows.sortedByDescending { it.score }
                .take(n.coerceAtLeast(1))
                .filter { it.selfLikeState == 0 }
    }

    // ── 生命周期 ─────────────────────────────────────────────────────────────

    override fun onEnable() {
        // 重新启用时重建协程作用域（onDisable 会 cancel 掉旧的）
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        // 旧版本可能把排行榜 intent 里的占位值 "#" 写进了 prefs，这里清掉，避免设置页显示成 "#"。
        if (lastRankIdValue.trim() == "#") lastRankIdValue = ""
        if (classAddLikeScene.isPlaceholder) {
            WeLogger.e(TAG, "未定位到点赞 NetScene（$ADD_LIKE_URI），一键点赞在本版本不可用")
        }
        if (methodRankUiOnCreate.isPlaceholder) {
            WeLogger.e(TAG, "未定位到微信运动排行榜页面（$RANK_UI_TAG），无法注入悬浮按钮")
        }

        if (!methodRankUiOnCreate.isPlaceholder) {
            runCatching {
                methodRankUiOnCreate.hookAfter {
                    runCatching { onRankUiCreated(thisObject) }
                        .onFailure { WeLogger.e(TAG, "处理微信运动排行榜页面失败", it) }
                }
            }.onFailure { WeLogger.e(TAG, "hook 微信运动排行榜页面失败", it) }
        }

        if (!methodAddLikeOnGYNetEnd.isPlaceholder) {
            runCatching {
                methodAddLikeOnGYNetEnd.hookAfter {
                    runCatching { onLikeSceneEnded(args.getOrNull(1) as? Int ?: -1) }
                        .onFailure { WeLogger.e(TAG, "处理点赞回包失败", it) }
                }
            }.onFailure { WeLogger.e(TAG, "hook 点赞回包失败", it) }
        } else {
            WeLogger.w(TAG, "点赞回包回调未定位到，将退化为「按发送成功计数」")
        }
    }

    override fun onDisable() {
        stopSession()
        runCatching { scope.cancel() }
        synchronized(likeLock) {
            queue.clear()
            retryAttempts.clear()
        }
    }

    // ── 排行榜页面：抓取参数 + 注入悬浮按钮 ────────────────────────────────────

    private fun onRankUiCreated(instance: Any?) {
        val activity = instance as? Activity ?: return
        val intent = activity.intent

        // 页面是不是我们自己拉起的？是的话不覆盖缓存——手搓/复用来的 Intent 可能是残缺的，
        // 一旦写进缓存就会一直复用残缺版本，表现成「跳过去了但页面秒退、只是后台刷新了数据」。
        val selfLaunched = selfLaunchAtUptime != 0L &&
            SystemClock.uptimeMillis() - selfLaunchAtUptime <= SELF_LAUNCH_WINDOW_MS
        selfLaunchAtUptime = 0L

        val rankId = runCatching { intent?.getStringExtra("rank_id") }.getOrNull().orEmpty()
        val appUsername = runCatching { intent?.getStringExtra("app_username") }.getOrNull().orEmpty()
        // 只打键名不打值：用来和真实入口的 extras 集合比对，判断手搓 Intent 能不能补全。
        val extraKeys = runCatching {
            intent?.extras?.keySet()?.joinToString(",").orEmpty()
        }.getOrNull().orEmpty()

        if (intent != null) {
            if (selfLaunched) {
                WeLogger.i(TAG, "排行榜页面由本模块拉起，跳过覆盖缓存 Intent（extras 键名=${extraKeys.ifBlank { "<无>" }}）")
            } else {
                runCatching { lastRankUiIntent = Intent(intent) }
                    .onFailure { WeLogger.w(TAG, "缓存排行榜 Intent 失败", it) }
                WeLogger.i(TAG, "已捕获排行榜入口 Intent（extras 键名=${extraKeys.ifBlank { "<无>" }}）")
            }
        }

        // 8.0.80 的排行榜页把真实 rankId 放在 fragment 里，intent 里的 extras 恒为 "#"。
        // "#" 不是有效值：一旦写进 prefs，设置页会显示成毫无信息量的 "#"，还会顶掉上次记住的真实 rankId。
        val rankIdClean = rankId.trim().takeUnless { it == "#" }.orEmpty()
        if (rankIdClean.isNotEmpty()) {
            sessionRankId = rankIdClean
            lastRankIdValue = rankIdClean
        }
        if (appUsername.isNotBlank()) {
            sessionAppUsername = appUsername.trim()
            lastAppUsernameValue = appUsername.trim()
        }
        WeLogger.i(
            TAG,
            "微信运动排行榜已打开 rankId=${rankId.ifBlank { "<空>" }}" +
                " appUsername=${appUsername.ifBlank { "<空>" }}" +
                " extras=${extraKeys.ifBlank { "<无>" }}"
        )

        injectFloatingButton(activity)
    }

    /**
     * 打开微信运动排行榜：优先复用**真实入口**缓存的 Intent；没有缓存时按微信自己的生产方参数补全构造。
     *
     * 参数依据（8.0.80 反编译 `bs4/w0.d()`，即微信运动卡片里那段）：
     * component=ExdeviceRankInfoUI、username=当前 wxid、key_is_latest=true、rank_id="#"、
     * key_only_show_latest_rank=true、app_username=微信运动、device_type=1。
     * 缺了 key_is_latest / key_only_show_latest_rank / device_type 时页面初始化完就结束，
     * 表现成「只刷新不显示」（v1375 就是这么漏的）。
     */
    private fun openRankPage(context: Context): RankPageResult {
        val cached = lastRankUiIntent
        val intent = if (cached != null) {
            Intent(cached)
        } else {
            Intent().apply {
                setClassName(WX_PACKAGE, RANK_UI_CLASS)
                val self = runCatching { WeApi.selfWxId }.getOrDefault("")
                if (self.isNotBlank()) putExtra("username", self)
                putExtra("key_is_latest", true)
                putExtra("rank_id", "#")
                putExtra("key_only_show_latest_rank", true)
                putExtra("app_username", "微信运动")
                putExtra("device_type", 1)
            }
        }
        if (context !is Activity) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        selfLaunchAtUptime = SystemClock.uptimeMillis()
        return runCatching {
            context.startActivity(intent)
            WeLogger.i(
                TAG,
                if (cached != null) "已跳转微信运动排行榜（复用缓存 Intent）"
                else "已跳转微信运动排行榜（按生产方参数补全构造）"
            )
            RankPageResult.OK
        }.getOrElse { e ->
            selfLaunchAtUptime = 0L
            WeLogger.e(TAG, "跳转微信运动排行榜失败", e)
            mainHandler.post { runCatching { showToast("打开排行榜失败，请手动进入「微信运动 → 排行榜」") } }
            RankPageResult.FAILED
        }
    }

    private fun injectFloatingButton(activity: Activity) {
        if (!injectFabValue) return
        val root = runCatching { activity.window?.decorView as? ViewGroup }.getOrNull() ?: run {
            WeLogger.w(TAG, "无法取得 decorView，跳过悬浮按钮注入")
            return
        }
        if (root.findViewWithTag<View>(FAB_TAG) != null) return

        val density = activity.resources.displayMetrics.density
        val button = TextView(activity).apply {
            tag = FAB_TAG
            text = "一键点赞"
            textSize = 13f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            val padH = (14 * density).toInt()
            val padV = (8 * density).toInt()
            setPadding(padH, padV, padH, padV)
            background = GradientDrawable().apply {
                setCornerRadius(24 * density)
                setColor(Color.parseColor("#07C160"))
            }
            setOnClickListener {
                runCatching { startLikeAll(gateHost = activity) }
                    .onFailure { e -> WeLogger.e(TAG, "一键点赞启动失败", e) }
            }
        }

        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.END
            rightMargin = (16 * density).toInt()
            bottomMargin = (150 * density).toInt()
        }

        runCatching { root.addView(button, lp) }
            .onFailure { e -> WeLogger.e(TAG, "注入一键点赞悬浮按钮失败", e) }
    }

    // ── 数据读取 ─────────────────────────────────────────────────────────────

    /**
     * 读取当前榜单快照。设置页的人数预估与真正点赞都走这里，保证「预估」与「实点」口径一致。
     * 返回 null 表示：点赞接口未定位 / 数据库未就绪 / 表内无数据。
     */
    private fun queryRankSnapshot(): RankSnapshot? {
        if (classAddLikeScene.isPlaceholder) return null

        if (!WeDatabaseApi.isReady) {
            WeLogger.w(TAG, "微信数据库尚未就绪，无法读取 $TABLE_RANK，请稍后重试")
            return null
        }

        // 第一步：只取 rankID 清单（GROUP BY 后只有几行），据此确定「表内最新 day 榜」。
        // 历史榜单只增不删，表里可能已有十万行，所以不能像以前那样把整表读进内存再过滤。
        val rankIds = WeDatabaseApi.executeQuery("SELECT rankID FROM $TABLE_RANK GROUP BY rankID")
            .mapNotNull { record ->
                val value = record["rankID"].asTrimmedString()
                if (value.isEmpty()) null else value
            }
        if (rankIds.isEmpty()) {
            WeLogger.w(TAG, "$TABLE_RANK 表暂无数据（需要先打开一次微信运动排行榜同步数据）")
            return null
        }

        // 排行榜 URL 里抓到的 rankId 有时只是 "#"（8.0.80 的排行榜页把真实 rankId 放在 fragment 里），
        // 拿 "#" 去和表里的 rankID 比对会把每一行都过滤掉 —— 日志里「100309 行、0 人可处理」就是这个。
        // 另外每人会留很多历史榜单行（一天一个 day_xxx），服务端只认最新那条的 rankID；
        // 传旧 day_xxx 的表现是 errCode=0 但 selfLikeState 不落库（诊断日志里 2025-04 的 rank 就是这个）。
        val sessionRank = sessionRankId.let { if (it == "#") "" else it.trim() }
        val lastRank = lastRankIdValue.let { if (it == "#") "" else it.trim() }
        val newestRank = rankIds.filter { it.startsWith("day_") }
            .maxByOrNull { it.removePrefix("day_").toLongOrNull() ?: 0L }
            .orEmpty()
        // 优先级：表内最新 day 榜单 > 页面抓到的 rankId > 上次记住的 rankId。
        // 页面/历史那两个可能早就过期（诊断日志构造参数里就是 2025-04 的 day_1744636137），
        // 过期 rank 服务端会静默丢弃，所以只在表里没 day_ 榜单时才退回它们。
        val preferRank = newestRank.ifBlank { sessionRank.ifBlank { lastRank } }
        val preferApp = sessionAppUsername.ifBlank { lastAppUsernameValue }

        // 第二步：只读当前这一份榜（约 250 行）。
        val columns = "rankID, appusername, username, selfLikeState, likecount, score"
        val records = if (preferRank.isNotEmpty()) {
            WeDatabaseApi.executeQuery(
                "SELECT $columns FROM $TABLE_RANK WHERE rankID = ?",
                arrayOf<Any>(preferRank),
            )
        } else {
            WeDatabaseApi.executeQuery("SELECT $columns FROM $TABLE_RANK")
        }
        if (records.isEmpty()) {
            WeLogger.w(TAG, "$TABLE_RANK 在当前榜单 ${preferRank.ifBlank { "<未限定>" }} 上没有数据")
            return RankSnapshot(preferRank, newestRank, emptyList())
        }

        val self = runCatching { WeApi.selfWxId }.getOrDefault("")
        val byUser = LinkedHashMap<String, RankRow>()
        for (record in records) {
            val username = record["username"].asTrimmedString()
            if (username.isEmpty()) continue
            if (self.isNotEmpty() && username == self) continue
            val state = record["selfLikeState"].asIntOrNull() ?: continue

            val rankId = record["rankID"].asTrimmedString()
            if (preferRank.isNotEmpty() && rankId.isNotEmpty() && rankId != preferRank) continue

            val appUsername = record["appusername"].asTrimmedString().ifBlank { preferApp }
            val row = RankRow(
                username = username,
                rankId = rankId,
                appUsername = appUsername,
                selfLikeState = state,
                likeCount = record["likecount"].asIntOrNull() ?: 0,
                score = record["score"].asLongOrNull() ?: 0L,
            )
            val existing = byUser[username]
            // 同一份榜里理论上不会重复；万一有，优先保留「未点赞」那行，避免已赞行把可点赞行顶掉。
            if (existing == null || (existing.selfLikeState != STATE_NOT_LIKED && state == STATE_NOT_LIKED)) {
                byUser[username] = row
            }
        }

        val rows = byUser.values.toList()
        WeLogger.i(
            TAG,
            "当前榜单 ${preferRank.ifBlank { "<未限定>" }} 共 ${records.size} 行、${rows.size} 人" +
                "（未点赞 ${rows.count { it.selfLikeState == STATE_NOT_LIKED }} 人）" +
                "（页面=${sessionRank.ifBlank { "<空>" }} / 历史=${lastRank.ifBlank { "<空>" }}" +
                " / 表内最新=${newestRank.ifBlank { "<空>" }} / 榜单总数 ${rankIds.size} 份）"
        )
        return RankSnapshot(preferRank, newestRank, rows)
    }

    /** 按本次会话选定的范围从快照里挑候选：全部好友 = 库里原顺序；前 N 名 = 步数降序取前 N 再筛未点赞。 */
    private fun candidatesFrom(snapshot: RankSnapshot): List<RankRow> {
        val candidates = if (runScope == SCOPE_TOP) {
            snapshot.unlikedInTop(runTopN)
        } else {
            snapshot.rows.filter { it.selfLikeState == STATE_NOT_LIKED }
        }
        val scores = candidates.map { it.score }
        val scoreRange = if (scores.isEmpty()) "<无>" else "${scores.min()}~${scores.max()}"
        WeLogger.i(
            TAG,
            "点赞范围=${if (runScope == SCOPE_TOP) "前 $runTopN 名" else "全部好友"}，" +
                "候选 ${candidates.size} 人（榜单 ${snapshot.totalCount} 人 / 未点赞 ${snapshot.unlikedCount} 人），" +
                "步数区间=$scoreRange"
        )
        return candidates
    }

    private fun Any?.asTrimmedString(): String = when (this) {
        null -> ""
        is String -> trim()
        else -> toString().trim()
    }

    private fun Any?.asIntOrNull(): Int? = when (this) {
        is Number -> toInt()
        is String -> trim().toIntOrNull()
        else -> null
    }

    private fun Any?.asLongOrNull(): Long? = when (this) {
        is Number -> toLong()
        is String -> trim().toLongOrNull()
        else -> null
    }

    // ── 一键点赞会话 ──────────────────────────────────────────────────────────

    /**
     * 开始一次点赞。默认参数取自已保存的 prefs（悬浮按钮走这条路径）；
     * 设置页点「立即点赞」时传入面板当前值——只影响本次运行，不写 prefs（落盘只发生在「保存」）。
     */
    private fun startLikeAll(
        scopeMode: String = scopeModeValue,
        topN: Int = topNValue,
        minInterval: String = minIntervalValue,
        maxInterval: String = maxIntervalValue,
        /** 榜单过期时用来弹确认框的宿主（设置页 / 排行榜页），为空则不做门禁直接执行。 */
        gateHost: Context? = null,
    ) {
        if (sessionActive) {
            showToastSafe("正在点赞中，请稍候…")
            return
        }
        runScope = if (scopeMode == SCOPE_TOP) SCOPE_TOP else SCOPE_ALL
        runTopN = topN.coerceIn(MIN_TOP_N, MAX_TOP_N)
        runMinInterval = minInterval
        runMaxInterval = maxInterval
        scope.launch {
            val snapshot = runCatching { queryRankSnapshot() }.getOrElse { e ->
                WeLogger.e(TAG, "查询微信运动排行数据失败", e)
                null
            }
            if (snapshot == null) {
                withContext(Dispatchers.Main) {
                    showToastSafe(
                        if (runScope == SCOPE_TOP) {
                            "前 $runTopN 名里没有可点赞的好友（都已点赞或榜单未同步）"
                        } else {
                            "没有可点赞的好友（排行数据为空或已全部点赞）"
                        }
                    )
                }
                return@launch
            }
            val rows = runCatching { candidatesFrom(snapshot) }.getOrElse { e ->
                WeLogger.e(TAG, "筛选点赞候选失败", e)
                emptyList()
            }
            val ageMinutes = snapshot.ageMinutes()
            withContext(Dispatchers.Main) {
                if (rows.isEmpty()) {
                    showToastSafe(
                        if (runScope == SCOPE_TOP) {
                            "前 $runTopN 名里没有可点赞的好友（都已点赞或榜单未同步）"
                        } else {
                            "没有可点赞的好友（排行数据为空或已全部点赞）"
                        }
                    )
                    return@withContext
                }
                // 新鲜度门禁：只做提示，绝不代微信发刷新请求。
                if (ageMinutes == null) {
                    WeLogger.w(TAG, "榜单 rankID 解析不出同步时间，跳过新鲜度门禁")
                }
                if (ageMinutes != null && ageMinutes > STALE_MINUTES && gateHost != null) {
                    WeLogger.w(TAG, "榜单已过期 ${ageMinutes} 分钟，先弹确认")
                    showStaleGate(gateHost, ageMinutes, rows)
                } else {
                    beginSession(rows)
                }
            }
        }
    }

    /** 榜单过期（>30 分钟）时的确认：要么去排行榜看一眼，要么仍按旧榜点赞。 */
    private fun showStaleGate(host: Context, ageMinutes: Long, rows: List<RankRow>) {
        val ageText = if (ageMinutes >= 60) {
            "${ageMinutes / 60} 小时 ${ageMinutes % 60} 分钟"
        } else {
            "$ageMinutes 分钟"
        }
        showComposeDialog(host) {
            AlertDialogContent(
                title = { Text("榜单可能已过期") },
                text = {
                    Text(
                        "当前榜单同步于 ${ageText}前，排行榜可能已经变化。\n" +
                            "建议先打开「微信运动 → 排行榜」看一眼，回来再点赞。"
                    )
                },
                confirmButton = {
                    Button(onClick = {
                        when (openRankPage(host)) {
                            RankPageResult.OK -> {
                                lastManualRefreshAtMillis = System.currentTimeMillis()
                                onDismiss()
                            }

                            RankPageResult.FAILED -> Unit
                        }
                    }) { Text("先去刷新") }
                },
                dismissButton = {
                    TextButton(onClick = {
                        onDismiss()
                        beginSession(rows)
                    }) { Text("仍按旧榜点赞") }
                },
            )
        }
    }

    private fun beginSession(rows: List<RankRow>) {
        synchronized(likeLock) {
            queue.clear()
            queue.addAll(rows)
            retryAttempts.clear()
            successCount = 0
            failCount = 0
            inFlight = null
            sessionActive = true
        }
        val scopeLabel = if (runScope == SCOPE_TOP) "前 $runTopN 名" else "全部好友"
        WeLogger.i(TAG, "开始一键点赞，范围=$scopeLabel，共 ${rows.size} 人")
        showToastSafe("开始点赞（$scopeLabel），共 ${rows.size} 人")
        sendNext()
    }

    private fun sendNext() {
        synchronized(likeLock) {
            if (!sessionActive) return
            if (queue.isEmpty()) {
                finishSessionLocked()
                return
            }
            val next = queue.removeFirst()
            inFlight = next
            dispatch(next)
        }
    }

    /** 必须在 likeLock 内调用。 */
    private fun dispatch(row: RankRow) {
        val sent = runCatching { sendLikeScene(row) }.getOrElse { e ->
            WeLogger.e(TAG, "构造点赞请求失败 username=${row.username}", e)
            false
        }

        if (sent) {
            armWatchdog(row)
            return
        }

        inFlight = null
        val attempt = (retryAttempts[row.username] ?: 0) + 1
        if (attempt <= MAX_SEND_RETRY) {
            retryAttempts[row.username] = attempt
            queue.addFirst(row)
            WeLogger.w(TAG, "点赞请求入队被拒，${attempt}/${MAX_SEND_RETRY} 次重试 username=${row.username}")
            mainHandler.postDelayed({ runCatching { sendNext() } }, 600L)
            return
        }

        failCount++
        WeLogger.e(TAG, "点赞请求多次入队失败，放弃 username=${row.username}")
        scheduleNextLocked()
    }

    /** 必须在 likeLock 内调用。 */
    private fun armWatchdog(row: RankRow) {
        watchdog?.let { mainHandler.removeCallbacks(it) }
        val runnable = Runnable {
            var timedOut = false
            synchronized(likeLock) {
                if (inFlight === row) {
                    inFlight = null
                    failCount++
                    timedOut = true
                }
            }
            if (timedOut) {
                WeLogger.w(TAG, "点赞回包超时（${SCENE_TIMEOUT_MS}ms）username=${row.username}")
                synchronized(likeLock) { scheduleNextLocked() }
            }
        }
        watchdog = runnable
        mainHandler.postDelayed(runnable, SCENE_TIMEOUT_MS)
    }

    /** 必须在 likeLock 内调用。 */
    private fun scheduleNextLocked() {
        if (!sessionActive) return
        if (queue.isEmpty()) {
            finishSessionLocked()
            return
        }
        val min = runMinInterval.toLongOrNull()?.coerceAtLeast(0L) ?: 300L
        val max = runMaxInterval.toLongOrNull()?.coerceAtLeast(0L) ?: 800L
        val safeMin = min.coerceAtLeast(100L)
        val safeMax = maxOf(max, safeMin)
        val delayMs = if (safeMax > safeMin) Random.nextLong(safeMin, safeMax) else safeMin
        mainHandler.postDelayed({ runCatching { sendNext() } }, delayMs)
    }

    /** 必须在 likeLock 内调用。 */
    private fun finishSessionLocked() {
        if (!sessionActive) return
        sessionActive = false
        inFlight = null
        watchdog?.let { mainHandler.removeCallbacks(it) }
        watchdog = null
        val ok = successCount
        val bad = failCount
        retryAttempts.clear()
        val scopeLabel = if (runScope == SCOPE_TOP) "前 $runTopN 名" else "全部好友"
        WeLogger.i(TAG, "一键点赞结束：范围=$scopeLabel，成功 $ok，失败 $bad")
        showToastSafe(if (bad > 0) "已点赞 $ok 人（失败 $bad）" else "已点赞 $ok 人")
    }

    private fun sendLikeScene(row: RankRow): Boolean {
        if (classAddLikeScene.isPlaceholder) {
            WeLogger.e(TAG, "点赞 NetScene 未定位到，跳过 username=${row.username}")
            return false
        }
        val appUsername = row.appUsername.ifBlank {
            sessionAppUsername.ifBlank { lastAppUsernameValue }
        }
        // 构造器：z92.r(username, app_username, state, rank_id)；state=1 表示点赞。
        val scene = classAddLikeScene.clazz.createInstance(
            row.username,
            appUsername,
            STATE_LIKED,
            row.rankId,
        )
        return WeNetSceneApi.sendNetScene(scene)
    }

    private fun onLikeSceneEnded(errCode: Int) {
        if (!sessionActive) return
        var finished = false
        val username = synchronized(likeLock) {
            val row = inFlight ?: return
            inFlight = null
            if (errCode == 0) successCount++ else failCount++
            watchdog?.let { mainHandler.removeCallbacks(it) }
            watchdog = null
            if (queue.isEmpty()) {
                finishSessionLocked()
                finished = true
            }
            row.username
        }
        if (errCode != 0) WeLogger.w(TAG, "点赞失败 errCode=$errCode username=$username")
        if (!finished) {
            synchronized(likeLock) { scheduleNextLocked() }
        }
    }

    private fun stopSession() {
        synchronized(likeLock) {
            if (!sessionActive) return
            sessionActive = false
            queue.clear()
            inFlight = null
            watchdog?.let { mainHandler.removeCallbacks(it) }
            watchdog = null
        }
        WeLogger.i(TAG, "一键点赞已停止（关闭功能）")
    }

    private fun showToastSafe(text: String) {
        runCatching { mainHandler.post { runCatching { showToast(text) } } }
    }

    // ── 设置页手动入口 ────────────────────────────────────────────────────────

    override fun onClick(context: ComponentActivity) {
        showComposeDialog(context) {
            var minInput by remember { mutableStateOf(minIntervalValue) }
            var maxInput by remember { mutableStateOf(maxIntervalValue) }
            var fabOn by remember { mutableStateOf(injectFabValue) }
            var scopeMode by remember {
                mutableStateOf(if (scopeModeValue == SCOPE_TOP) SCOPE_TOP else SCOPE_ALL)
            }
            var topNInput by remember {
                mutableStateOf(topNValue.coerceIn(MIN_TOP_N, MAX_TOP_N).toString())
            }

            // 只读快照：打开面板时读一次，之后人数预估都在内存里算，不再打库。
            var snapshot by remember { mutableStateOf<RankSnapshot?>(null) }
            var snapshotLoaded by remember { mutableStateOf(false) }

            // 「点击刷新」的状态：refreshing = 正在等微信落库；refreshHint = 节流/超时提示；
            // pollToken 每点一次 +1，触发下面那个 1 秒 × 10 次的轮询（同一时刻只会有一个在跑）。
            var refreshing by remember { mutableStateOf(false) }
            var refreshHint by remember { mutableStateOf<String?>(null) }
            var pollToken by remember { mutableStateOf(0) }
            var pollBaseline by remember { mutableStateOf("") }

            LaunchedEffect(Unit) {
                val loaded = withContext(Dispatchers.IO) {
                    runCatching { queryRankSnapshot() }.getOrElse { e ->
                        WeLogger.e(TAG, "读取排行快照失败", e)
                        null
                    }
                }
                snapshot = loaded
                snapshotLoaded = true
            }

            // 跳转后每秒读一次本地榜，最多 10 次：微信落库有 2~3 秒延迟，onResume 一次性读通常读不到新榜。
            LaunchedEffect(pollToken) {
                if (pollToken <= 0) return@LaunchedEffect
                var updated = false
                for (second in 1..REFRESH_POLL_MAX) {
                    delay(REFRESH_POLL_INTERVAL_MS)
                    val latest = withContext(Dispatchers.IO) {
                        runCatching { queryRankSnapshot() }.getOrElse { null }
                    } ?: continue
                    snapshot = latest
                    snapshotLoaded = true
                    val newest = latest.newestRankId
                    if (newest.isNotBlank() && (pollBaseline.isBlank() || newest != pollBaseline)) {
                        updated = true
                        WeLogger.i(TAG, "手动刷新完成：${pollBaseline.ifBlank { "<空>" }} -> $newest（第 $second 秒）")
                        break
                    }
                }
                refreshing = false
                if (!updated) {
                    refreshHint = "10 秒内没取到新榜，可稍后再试或手动打开排行榜"
                    WeLogger.w(TAG, "手动刷新超时：10 秒内未出现新榜（基准 ${pollBaseline.ifBlank { "<空>" }}）")
                }
            }

            val sceneReady = !classAddLikeScene.isPlaceholder
            val pageReady = !classRankUi.isPlaceholder && !methodRankUiOnCreate.isPlaceholder
            val topN = topNInput.toIntOrNull()
            val topNValid = topN != null && topN in MIN_TOP_N..MAX_TOP_N
            val topInvalid = scopeMode == SCOPE_TOP && !topNValid
            val currentSnapshot = snapshot

            val estimateText = when {
                !snapshotLoaded -> "正在读取当前榜单…"
                currentSnapshot == null -> "尚未同步榜单，请先打开一次「微信运动 → 排行榜」"
                scopeMode == SCOPE_TOP && topInvalid -> "请输入 $MIN_TOP_N ~ $MAX_TOP_N 之间的人数"
                scopeMode == SCOPE_TOP -> "当前榜单共 ${currentSnapshot.totalCount} 人，未点赞 ${currentSnapshot.unlikedCount} 人；" +
                    "前 ${topN ?: DEFAULT_TOP_N} 名中未点赞 ${currentSnapshot.unlikedInTop(topN ?: DEFAULT_TOP_N).size} 人" +
                    "（步数降序，已赞跳过不补位）"
                else -> "当前榜单共 ${currentSnapshot.totalCount} 人，未点赞 ${currentSnapshot.unlikedCount} 人"
            }

            // 「最近同步」改用表内推断的信息（时间 + 人数），不再直接显示 intent 里的 "#"。
            val syncedRankId = currentSnapshot?.newestRankId?.takeIf { it.isNotBlank() }
                ?: currentSnapshot?.preferRank.orEmpty()
            val syncMillis = currentSnapshot?.syncedAtMillis
            val syncAge = currentSnapshot?.ageMinutes()
            val stale = syncAge != null && syncAge > STALE_MINUTES
            val syncTotal = currentSnapshot?.totalCount ?: 0
            val syncUnliked = currentSnapshot?.unlikedCount ?: 0
            val syncHeadline = when {
                !snapshotLoaded -> "最近同步：正在读取…"
                refreshing -> "最近同步：刷新中…"
                syncedRankId.isBlank() -> "最近同步：尚未同步"
                syncMillis != null -> "最近同步：${rankDateTimeLabel(syncMillis)} · $syncTotal 人"
                else -> "最近同步：$syncedRankId"
            }
            val syncSupporting = when {
                !snapshotLoaded -> "正在读取本地排行缓存"
                syncedRankId.isBlank() -> "打开一次「微信运动 → 排行榜」即可自动捕获"
                refreshing -> "正在拉取最新榜单，返回后自动更新…"
                refreshHint != null -> "榜单 $syncedRankId · 未点赞 $syncUnliked 人\n$refreshHint"
                stale -> "榜单 $syncedRankId · 未点赞 $syncUnliked 人\n已过期 $syncAge 分钟，点击刷新榜单"
                else -> "榜单 $syncedRankId · 未点赞 $syncUnliked 人\n点击刷新（返回后自动更新）"
            }
            val syncTone = when {
                !snapshotLoaded -> SportStatusTone.OK
                refreshing -> SportStatusTone.OK
                syncedRankId.isBlank() -> SportStatusTone.BAD
                stale -> SportStatusTone.WARN
                else -> SportStatusTone.OK
            }

            /** 只有「保存」才落盘；点「立即点赞」只影响本次运行。 */
            fun commitToPrefs() {
                minIntervalValue = minInput.ifBlank { DEFAULT_MIN_INTERVAL }
                maxIntervalValue = maxInput.ifBlank { DEFAULT_MAX_INTERVAL }
                injectFabValue = fabOn
                scopeModeValue = if (scopeMode == SCOPE_TOP) SCOPE_TOP else SCOPE_ALL
                if (topNValid) topNValue = topN ?: DEFAULT_TOP_N
            }

            AlertDialogContent(
                title = { Text("微信运动一键点赞") },
                text = {
                    DefaultColumn(Modifier.verticalScroll(rememberScrollState())) {
                        SportStatusRow(
                            tone = if (sceneReady) SportStatusTone.OK else SportStatusTone.BAD,
                            headline = if (sceneReady) "点赞接口：已定位" else "点赞接口：当前版本不可用",
                            supporting = if (sceneReady) "CGI $ADD_LIKE_URI"
                            else "未在当前微信版本定位到点赞接口（已写入日志），可改用微信运动页面手动点赞",
                        )
                        SportStatusRow(
                            tone = if (pageReady) SportStatusTone.OK else SportStatusTone.BAD,
                            headline = if (pageReady) "排行页入口：已就绪" else "排行页入口：当前版本不可用",
                            supporting = if (pageReady) "打开「微信运动 → 排行榜」后右下角会出现「一键点赞」按钮"
                            else "未在当前微信版本定位到排行榜页面（已写入日志），只能使用下方手动入口",
                        )
                        SportStatusRow(
                            tone = syncTone,
                            headline = syncHeadline,
                            supporting = syncSupporting,
                            onClick = if (pageReady) {
                                {
                                    // 不关面板：跳过去、返回后还是这个面板，轮询已经把数据刷新好。
                                    val now = System.currentTimeMillis()
                                    val waitMs = REFRESH_THROTTLE_MS - (now - lastManualRefreshAtMillis)
                                    if (refreshing) {
                                        refreshHint = "正在刷新，稍等…"
                                    } else if (waitMs > 0) {
                                        refreshHint = "刚刚刷新过，还需等 ${(waitMs / 1000L).coerceAtLeast(1L)} 秒"
                                        WeLogger.i(TAG, "手动刷新被 60 秒节流拦下，剩余 ${waitMs / 1000L} 秒")
                                    } else {
                                        when (openRankPage(context)) {
                                            RankPageResult.OK -> {
                                                lastManualRefreshAtMillis = now
                                                refreshHint = null
                                                refreshing = true
                                                pollBaseline = currentSnapshot?.newestRankId.orEmpty()
                                                pollToken += 1
                                            }

                                            RankPageResult.FAILED -> Unit
                                        }
                                    }
                                }
                            } else {
                                null
                            },
                        )
                        TextField(
                            value = minInput,
                            onValueChange = { minInput = it.filter { c -> c.isDigit() }.take(5) },
                            label = { Text("点赞间隔下限 (毫秒)") },
                            supportingText = { Text("默认 300，低于 100 会被抬到 100") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                        )
                        TextField(
                            value = maxInput,
                            onValueChange = { maxInput = it.filter { c -> c.isDigit() }.take(5) },
                            label = { Text("点赞间隔上限 (毫秒)") },
                            supportingText = { Text("默认 800，实际在 [下限, 上限) 随机") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                        )
                        ListItem(
                            trailingContent = {
                                Switch(checked = fabOn, onCheckedChange = { fabOn = it })
                            },
                            headlineContent = { Text("注入排行榜悬浮按钮") },
                            supportingContent = { Text("关闭后仅在设置页手动执行") },
                        )

                        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                        Text(
                            text = "点赞范围",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                        )
                        Column(Modifier.selectableGroup()) {
                            SportModeRow(
                                title = "全部好友",
                                summary = "排行榜上所有未点赞的人，通常几十到几百人",
                                checked = scopeMode == SCOPE_ALL,
                                onClick = { scopeMode = SCOPE_ALL },
                            )
                            SportModeRow(
                                title = "只点赞前 N 名",
                                summary = "只处理步数排名靠前的人，避免一次点几百人",
                                checked = scopeMode == SCOPE_TOP,
                                onClick = { scopeMode = SCOPE_TOP },
                            )
                        }

                        if (scopeMode == SCOPE_TOP) {
                            // 错误提示只保留下方预估行那一处，输入框不再挂 supportingText（避免上下两行重复）。
                            TextField(
                                value = topNInput,
                                onValueChange = { topNInput = it.filter { c -> c.isDigit() }.take(3) },
                                label = { Text("点赞人数 N") },
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                singleLine = true,
                            )
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 2.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "快捷",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                listOf(10, 20, 50).forEach { preset ->
                                    FilterChip(
                                        selected = topNInput == preset.toString(),
                                        onClick = { topNInput = preset.toString() },
                                        label = { Text("$preset") },
                                    )
                                }
                            }
                        }

                        Text(
                            text = estimateText,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (topInvalid) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                        )

                        Button(
                            enabled = sceneReady && !topInvalid && !sessionActive,
                            onClick = {
                                // 面板值只用于本次运行，不写 prefs（落盘只在「保存」）。
                                startLikeAll(
                                    scopeMode = scopeMode,
                                    topN = topN ?: topNValue,
                                    minInterval = minInput.ifBlank { DEFAULT_MIN_INTERVAL },
                                    maxInterval = maxInput.ifBlank { DEFAULT_MAX_INTERVAL },
                                    gateHost = context,
                                )
                                onDismiss()
                            },
                        ) {
                            Text(
                                when {
                                    sessionActive -> "点赞进行中…"
                                    !sceneReady -> "点赞接口不可用"
                                    scopeMode == SCOPE_TOP -> "立即为前 ${topN ?: DEFAULT_TOP_N} 名点赞"
                                    else -> "立即为全部好友点赞"
                                }
                            )
                        }
                    }
                },
                confirmButton = {
                    Button(onClick = {
                        commitToPrefs()
                        onDismiss()
                    }) { Text("保存") }
                },
                dismissButton = { TextButton(onDismiss) { Text("取消") } },
            )
        }
    }

    /** `day_20261206` / `day_1744636137` 这类 rank_id 的后缀换算成毫秒，解不出返回 null。 */
    private fun rankMillis(rankId: String): Long? {
        if (!rankId.startsWith("day_")) return null
        val raw = rankId.removePrefix("day_").trim()
        if (raw.isEmpty() || raw.any { !it.isDigit() }) return null
        return when (raw.length) {
            8 -> runCatching { SimpleDateFormat("yyyyMMdd", Locale.US).parse(raw)?.time }.getOrNull()
            10 -> raw.toLongOrNull()?.times(1000L)
            13 -> raw.toLongOrNull()
            else -> null
        }
    }

    /** 榜单同步时间的人读格式：`12-06 11:43`。 */
    private fun rankDateTimeLabel(millis: Long): String =
        runCatching { SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(millis)) }
            .getOrDefault("")

    override fun onBeforeToggle(newState: Boolean, context: Context): Boolean {
        if (newState) {
            showComposeDialog(context) {
                AlertDialogContent(
                    title = { Text("提示") },
                    text = {
                        val scopeLabel = if (scopeModeValue == SCOPE_TOP) {
                            "排行榜步数排名前 $topNValue 名"
                        } else {
                            "排行榜里的所有好友"
                        }
                        Text("一键点赞会给${scopeLabel}点赞，属于自动化操作，存在账号异常风险，确定启用吗？")
                    },
                    confirmButton = {
                        Button(onClick = {
                            applyToggle(true)
                            onDismiss()
                        }) { Text("确定") }
                    },
                    dismissButton = { TextButton(onDismiss) { Text("取消") } },
                )
            }
            return false
        }
        return true
    }
}

/** 设置页状态行的三态：正常（绿）、需注意（橙，例如榜单尚未同步）、不可用（红）。 */
private enum class SportStatusTone { OK, WARN, BAD }

@Composable
private fun SportStatusRow(
    tone: SportStatusTone,
    headline: String,
    supporting: String,
    onClick: (() -> Unit)? = null,
) {
    val dotColor = when (tone) {
        SportStatusTone.OK -> ComposeColor(0xFF34C759)
        SportStatusTone.WARN -> ComposeColor(0xFFFF9F0A)
        SportStatusTone.BAD -> ComposeColor(0xFFFF453A)
    }
    val headlineColor = when (tone) {
        SportStatusTone.OK -> ComposeColor.Unspecified
        SportStatusTone.WARN -> ComposeColor(0xFFFF9F0A)
        SportStatusTone.BAD -> ComposeColor(0xFFFF453A)
    }
    ListItem(
        modifier = Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        headlineContent = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("●", color = dotColor, fontSize = 12.sp)
                Spacer(Modifier.width(8.dp))
                Text(headline, color = headlineColor)
            }
        },
        supportingContent = {
            Text(
                supporting,
                color = if (tone == SportStatusTone.BAD) ComposeColor(0xFFFF453A)
                else ComposeColor.Unspecified,
            )
        },
    )
}

@Composable
private fun SportModeRow(title: String, summary: String, checked: Boolean, onClick: () -> Unit) {
    ListItem(
        modifier = Modifier
            .clickable(onClick = onClick)
            .fillMaxWidth(),
        leadingContent = { RadioButton(selected = checked, onClick = null) },
        supportingContent = { Text(summary) },
        headlineContent = { Text(title) },
    )
}
