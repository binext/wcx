package com.Johnny.wcx.features.items.moments

import android.content.ContentValues
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.ujhhgtg.reflekt.reflekt
import com.Johnny.wcx.features.api.core.WeApi
import com.Johnny.wcx.features.api.core.WeDatabaseApi
import com.Johnny.wcx.features.api.core.WeDatabaseListenerApi
import com.Johnny.wcx.features.api.ui.WeMomentsApi
import com.Johnny.wcx.features.core.Feature
import com.Johnny.wcx.preferences.WePrefs
import com.Johnny.wcx.ui.content.AlertDialogContent
import com.Johnny.wcx.ui.content.Button
import com.Johnny.wcx.ui.content.ContactsSelector
import com.Johnny.wcx.ui.content.DefaultColumn
import com.Johnny.wcx.ui.content.TextButton
import com.Johnny.wcx.ui.utils.showComposeDialog
import com.Johnny.wcx.utils.WeLogger
import com.Johnny.wcx.utils.android.showToast
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

@Feature(
    name = "自动点赞",
    categories = ["朋友圈"],
    description = "浏览或后台刷新时自动点赞"
)
object AutoLikeMoments : AutoMomentsBase(),
    WeDatabaseListenerApi.IInsertListener,
    WeDatabaseListenerApi.IUpdateListener,
    AutoRefresh.IRefreshListener {

    override val TAG = "AutoLikeMoments"

    private const val MODE_WHEN_SEEN = 0
    private const val MODE_ALL_LOADED = 1
    private const val ACTION_LIKE = 0
    private const val ACTION_UNLIKE = 1
    private const val RETRY_INTERVAL_MS = 30_000L
    private val loggedInterceptedSkips = android.util.LruCache<Triple<String?, Long, String>, Unit>(256)

    private const val MAX_ACTION_DELAY_MS = 300_000L

    private val handledSnsIds = ConcurrentHashMap.newKeySet<String>()
    private val lastAttemptAt = ConcurrentHashMap<String, Long>()
    private val actionLock = Any()

    @Volatile
    private var lastActionSentAt = 0L

    /** 候选计数只在全量模式下参与「仅在有候选时刷新」判断；其余情况返回 -1（不参与，刷新照旧）。 */
    private val candidateProvider = AutoRefresh.ICandidateProvider {
        if (currentMode != MODE_ALL_LOADED) -1
        else runCatching { countPendingCandidates() }.getOrDefault(-1)
    }

    override fun onEnable() {
        WeDatabaseListenerApi.addListener(this)
        AutoRefresh.addListener(this)
        AutoRefresh.addCandidateProvider(candidateProvider)

        installTimelineHooks()

        // 用户手动关闭再次打开时，水位要从「此刻」重算；进程重启不经过 onDisable，不会误触。
        if (consumeWatermarkResetPending()) {
            resetWatermark("re_enable")
        }

        if (currentMode == MODE_ALL_LOADED) {
            scanCachedTargetMoments()
        }
    }

    override fun onDisable() {
        WeDatabaseListenerApi.removeListener(this)
        AutoRefresh.removeListener(this)
        AutoRefresh.removeCandidateProvider(candidateProvider)
        markWatermarkResetPending()
    }

    /** Called by [AutoRefresh] on every scheduled refresh cycle. */
    override fun onRefresh() {
        if (currentMode == MODE_ALL_LOADED) {
            scanCachedTargetMoments()
        }
    }

    override fun onClick(context: ComponentActivity) {
        showComposeDialog(context) {
            var mode by remember { mutableIntStateOf(currentMode) }
            var action by remember { mutableIntStateOf(currentAction) }
            var delayInput by remember { mutableStateOf(actionDelayMs.toString()) }
            var useWhitelist by remember { mutableStateOf(momentsUseWhitelist) }
            var optimistic by remember { mutableStateOf(optimisticEnabled) }

            AlertDialogContent(
                title = { Text("自动点赞") },
                text = {
                    DefaultColumn(Modifier.verticalScroll(rememberScrollState())) {
                        ListItem(
                            modifier = Modifier.clickable { useWhitelist = !useWhitelist },
                            trailingContent = { Switch(checked = useWhitelist, onCheckedChange = null) },
                            supportingContent = { Text(if (useWhitelist) "仅对选中联系人点赞" else "对选中联系人跳过点赞") },
                            headlineContent = { Text(if (useWhitelist) "黑名单 [> 白名单 <]" else "[> 黑名单 <] 白名单") },
                        )

                        ListItem(
                            modifier = Modifier.clickable {
                                val regularContacts = WeDatabaseApi.getFriends() + WeDatabaseApi.getGroups()
                                val currentList = if (useWhitelist) momentsWhitelist else momentsBlacklist

                                showComposeDialog(context) {
                                    ContactsSelector(
                                        title = if (useWhitelist) "选择白名单" else "选择黑名单",
                                        contacts = regularContacts,
                                        initialSelectedWxIds = currentList,
                                        onDismiss = onDismiss
                                    ) { selectedIds ->
                                        if (useWhitelist) {
                                            momentsWhitelist = selectedIds
                                        } else {
                                            momentsBlacklist = selectedIds
                                        }
                                        showToast("已保存 ${selectedIds.size} 个联系人, 重启微信以使更改生效")
                                        onDismiss()
                                    }
                                }
                            },
                            supportingContent = { Text("点击选择联系人") },
                            headlineContent = { Text(if (useWhitelist) "配置白名单" else "配置黑名单") },
                        )

                        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

                        Text(
                            text = "操作类型",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                        )
                        Column(Modifier.selectableGroup()) {
                            ModeRow(
                                title = "自动点赞模式",
                                summary = "浏览或同步朋友圈时, 自动给指定目标点赞",
                                checked = action == ACTION_LIKE,
                                onClick = { action = ACTION_LIKE }
                            )
                            ModeRow(
                                title = "取消点赞模式",
                                summary = "浏览或同步朋友圈时, 自动取消你已点过的赞",
                                checked = action == ACTION_UNLIKE,
                                onClick = { action = ACTION_UNLIKE }
                            )
                        }

                        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

                        Text(
                            text = "运行机制",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                        )
                        Column(Modifier.selectableGroup()) {
                            ModeRow(
                                title = "刷到时即时处理",
                                summary = "仅在滚动浏览朋友圈、视图可见时触发对应操作",
                                checked = mode == MODE_WHEN_SEEN,
                                onClick = { mode = MODE_WHEN_SEEN }
                            )
                            ModeRow(
                                title = "后台自动处理（启用后的新动态）",
                                summary = "随自动刷新增量处理启用后收到的新动态，不补历史\n需启用「朋友圈/自动刷新」",
                                checked = mode == MODE_ALL_LOADED,
                                onClick = { mode = MODE_ALL_LOADED }
                            )
                        }

                        ListItem(
                            modifier = Modifier.clickable { optimistic = !optimistic },
                            trailingContent = { Switch(checked = optimistic, onCheckedChange = null) },
                            headlineContent = { Text("乐观置位（推荐开）") },
                            supportingContent = { Text("仅后台模式：发送前先本地置为已赞并写回，界面立即生效；服务端拒绝时下次刷新自动复原") },
                        )

                        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

                        TextField(
                            value = delayInput,
                            onValueChange = { delayInput = it.filter { c -> c.isDigit() }.take(6) },
                            label = { Text("操作间隔 (毫秒)") },
                            supportingText = { Text("在实际发送点赞/取消点赞请求之间等待") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                },
                dismissButton = {
                    TextButton(onDismiss) { Text("取消") }
                },
                confirmButton = {
                    Button(
                        onClick = {
                            momentsUseWhitelist = useWhitelist
                            // 只有用户主动从「刷到时即时处理」切回后台模式才重算水位；改其它参数不动。
                            val switchedToAllLoaded = mode == MODE_ALL_LOADED && currentMode != MODE_ALL_LOADED
                            currentMode = mode
                            currentAction = action
                            actionDelayMs = (delayInput.toLongOrNull() ?: 0L).coerceIn(0L, MAX_ACTION_DELAY_MS)
                            optimisticEnabled = optimistic
                            handledSnsIds.clear()
                            lastAttemptAt.clear()
                            if (switchedToAllLoaded) {
                                resetWatermark("mode_switch")
                            }
                            showToast("已保存")
                            if (mode == MODE_ALL_LOADED) {
                                scanCachedTargetMoments()
                            }
                            onDismiss()
                        }
                    ) {
                        Text("保存")
                    }
                }
            )
        }
    }

    override fun onInsert(table: String, values: ContentValues) {
        processSnsInfoValues(table, values)
    }

    override fun onUpdate(table: String, values: ContentValues, whereClause: String?, whereArgs: Array<String>?, conflictAlgorithm: Int) {
        processSnsInfoValues(table, values)
    }

    override fun processVisibleItems(list: ViewGroup) {
        // In whitelist mode, bail if the list is empty. In blacklist mode, an empty blacklist means
        // "process everyone" so we must not bail.
        if (momentsUseWhitelist && momentsWhitelist.isEmpty()) return
        for (i in 0 until list.childCount) {
            runCatching {
                locateSnsInfo(list.getChildAt(i))?.let { processSnsInfoAsync(it, "visible") }
            }.onFailure {
                WeLogger.w(TAG, "failed to process visible Moments item", it)
            }
        }
    }

    private fun processSnsInfoValues(table: String, values: ContentValues) {
        if (table != "SnsInfo") return
        if (currentMode != MODE_ALL_LOADED) return

        val owner = values.getAsString("userName")?.trim().orEmpty()
        if (!isTarget(owner)) return

        // 水位过滤：启用前的历史动态不补赞（与扫描 SQL 同一语义）。
        // sourceType 不再在这里筛（语义未吃透，交给对象级门控 isDieItem/isSourceExist 判）。
        val createTime = values.getAsLong("createTime") ?: 0L
        val watermark = WePrefs.getLongOrDef(watermarkKey(WeApi.selfWxId), 0L)
        if (watermark > 0L && createTime <= watermark) return

        val action = currentAction
        val likeFlag = values.getAsInteger("likeFlag") ?: 0
        if (action == ACTION_LIKE && likeFlag != 0) return
        if (action == ACTION_UNLIKE && likeFlag == 0) return

        val snsId = values.getAsLong("snsId") ?: return
        if (AntiMomentsDelete.wasIntercepted(WeApi.selfWxId, snsId) ||
            AntiMomentsDelete.hasInterceptMarker(values.getAsByteArray("content"))
        ) {
            logInterceptedSkip(snsId, "database")
            return
        }
        val snsInfo = WeMomentsApi.getSnsInfoBySnsId(snsId) ?: return
        processSnsInfoAsync(snsInfo, "database")
    }

    private fun scanCachedTargetMoments() {
        if (momentsUseWhitelist && momentsWhitelist.isEmpty()) return
        thread(name = "ScanMomentsToAutoLikeThread") {
            WeLogger.d(TAG, "scanCachedTargetMoments: scanning (useWhitelist=$momentsUseWhitelist)")
            val snsIds = runCatching {
                queryCachedTargetSnsIds()
            }.onFailure {
                WeLogger.w(TAG, "failed to query cached target moments", it)
            }.getOrDefault(emptyList())

            WeLogger.d(TAG, "scanCachedTargetMoments: found ${snsIds.size} cached moments")
            for (snsId in snsIds) {
                val snsInfo = WeMomentsApi.getSnsInfoBySnsId(snsId) ?: run {
                    WeLogger.w(TAG, "scanCachedTargetMoments: failed to get snsInfo for snsId=$snsId")
                    continue
                }
                WeLogger.d(TAG, "scanCachedTargetMoments: processing snsId=$snsId")
                processSnsInfo(snsInfo, "cached")
            }
        }
    }

    // ── 增量水位（createTime > 启用时刻，按账号持久化，不补历史） ──────────

    private fun watermarkKey(wxid: String) = "moments_auto_like_watermark_$wxid"
    private fun watermarkPendingKey(wxid: String) = "moments_auto_like_watermark_pending_$wxid"

    /** 把水位改写成「此刻」：此前发布的动态一律不再补赞。 */
    private fun resetWatermark(reason: String): Long {
        val self = WeApi.selfWxId
        if (self.isEmpty()) return 0L
        val now = System.currentTimeMillis() / 1000
        WePrefs.putLong(watermarkKey(self), now)
        WeLogger.i(TAG, "al.watermark reset wxid=$self at=$now reason=$reason (不补历史)")
        return now
    }

    /** 记录「功能被手动关闭」，供下次 onEnable 判断是否要重算水位。 */
    private fun markWatermarkResetPending() {
        val self = WeApi.selfWxId
        if (self.isEmpty()) return
        WePrefs.putBool(watermarkPendingKey(self), true)
    }

    private fun consumeWatermarkResetPending(): Boolean {
        val self = WeApi.selfWxId
        if (self.isEmpty()) return false
        val key = watermarkPendingKey(self)
        if (!WePrefs.containsKey(key)) return false
        WePrefs.remove(key)
        return true
    }

    /** 首次启用把水位定为当前时刻；换账号各自独立。createTime 单位为秒（与微信一致）。 */
    private fun ensureWatermark(): Long {
        val self = WeApi.selfWxId
        if (self.isEmpty()) return 0L
        val key = watermarkKey(self)
        val existing = WePrefs.getLongOrDef(key, 0L)
        if (existing > 0L) {
            WeLogger.i(TAG, "al.watermark keep wxid=$self at=$existing")
            return existing
        }
        val now = System.currentTimeMillis() / 1000
        WePrefs.putLong(key, now)
        WeLogger.i(TAG, "al.watermark init wxid=$self at=$now (不补历史)")
        return now
    }

    /** 点赞/取消点赞谓词 + 黑白名单过滤（扫描与候选计数共用，保证两者口径一致）。白名单模式且名单为空返回 null。 */
    private fun targetFilters(): Pair<String, Array<Any>>? {
        val likePredicate = if (currentAction == ACTION_UNLIKE) {
            "IFNULL(likeFlag, 0) != 0"
        } else {
            "IFNULL(likeFlag, 0) = 0"
        }

        val (userFilter, args) = if (momentsUseWhitelist) {
            val whitelist = momentsWhitelist
            if (whitelist.isEmpty()) return null
            val placeholders = whitelist.joinToString(",") { "?" }
            "AND userName IN ($placeholders)" to whitelist.map { it as Any }.toTypedArray()
        } else {
            val blacklist = momentsBlacklist
            if (blacklist.isEmpty()) {
                "" to emptyArray()
            } else {
                val placeholders = blacklist.joinToString(",") { "?" }
                "AND userName NOT IN ($placeholders)" to blacklist.map { it as Any }.toTypedArray()
            }
        }
        return "$likePredicate $userFilter" to args
    }

    /** 「仅在有候选时刷新」用的轻量计数：只查库不加载对象；广告等对象级门控数不进去（粗筛，宁可多刷不漏刷）。 */
    private fun countPendingCandidates(): Int {
        val (filters, filterArgs) = targetFilters() ?: return 0
        val self = WeApi.selfWxId
        if (self.isEmpty()) return 0
        val watermark = WePrefs.getLongOrDef(watermarkKey(self), 0L)
        if (watermark <= 0L) return 0
        val now = System.currentTimeMillis() / 1000
        val sql = """
            SELECT COUNT(*) FROM SnsInfo
            WHERE $filters
              AND snsId != 0
              AND createTime > ? AND createTime <= ?
              AND userName <> ?
              AND userName NOT LIKE '%@stranger'
        """.trimIndent()
        val args: Array<Any> = arrayOf<Any>(*filterArgs, watermark, now, self)
        // querySnsDb 返回 List<Map>（整行转 Map），COUNT(*) 取第一列。
        val rows = runCatching {
            WeMomentsApi.querySnsDb(sql, args.map { it.toString() }.toTypedArray())
        }.getOrDefault(emptyList())
        return (rows.firstOrNull()?.values?.firstOrNull() as? Number)?.toInt() ?: 0
    }

    private fun queryCachedTargetSnsIds(): List<Long> {
        val (filters, filterArgs) = targetFilters() ?: return emptyList()
        val watermark = ensureWatermark()
        if (watermark <= 0L) return emptyList()
        val now = System.currentTimeMillis() / 1000
        val self = WeApi.selfWxId

        // sourceType 只观测不筛（位域语义未定：本地基线按 =0 取，SQL 侧按 &2 取，先拿真机分布再定条件）。
        logSourceTypeDistribution(watermark, now)

        val sql = """
            SELECT snsId
            FROM SnsInfo
            WHERE $filters
              AND snsId != 0
              AND createTime > ? AND createTime <= ?
              AND userName <> ?
              AND userName NOT LIKE '%@stranger'
            ORDER BY createTime ASC, snsId ASC
        """.trimIndent()
        val args: Array<Any> = arrayOf<Any>(*filterArgs, watermark, now, self)

        WeLogger.d(TAG, "al.scan sql=$sql, args=${args.joinToString(",")}")

        val stringArgs = args.map { it.toString() }.toTypedArray()

        // 朋友圈数据在独立的 SnsMicroMsg.db 里，主库查 SnsInfo 会报 no such table。
        if (WeMomentsApi.isSnsDbAvailable()) {
            val rows = runCatching { WeMomentsApi.querySnsDb(sql, stringArgs) }.getOrDefault(emptyList())
            WeLogger.d(TAG, "queryCachedTargetSnsIds: ${rows.size} rows from sns db")
            return rows.mapNotNull { (it["snsId"] as? Number)?.toLong() }
        }

        // 回退主库（老版本/定位失败时行为保持原样，且不缓存失败，下次还会重试）
        val result = mutableListOf<Long>()
        runCatching {
            WeDatabaseApi.rawQuery(sql, args).use { cursor ->
                WeLogger.d(TAG, "queryCachedTargetSnsIds: cursor count=${cursor.count}")
                while (cursor.moveToNext()) {
                    result += cursor.getLong(0)
                }
            }
        }.onFailure { WeLogger.w(TAG, "queryCachedTargetSnsIds: 主库回退查询失败（SnsInfo 不在主库）: ${it.message}") }
        WeLogger.d(TAG, "queryCachedTargetSnsIds: returning ${result.size} results")
        return result
    }

    private fun logSourceTypeDistribution(watermark: Long, now: Long) {
        runCatching {
            val rows = WeMomentsApi.querySnsDb(
                "SELECT sourceType, COUNT(*) FROM SnsInfo WHERE createTime > ? AND createTime <= ? GROUP BY sourceType",
                arrayOf(watermark.toString(), now.toString())
            )
            WeLogger.i(
                TAG,
                "al.scan srcDist={" + rows.joinToString(" ") { row ->
                    val v = row.values.toList()
                    "${v.getOrNull(0)}:${v.getOrNull(1)}"
                } + "}"
            )
        }
    }

    private fun processSnsInfo(snsInfo: Any, source: String) {
        val owner = WeMomentsApi.getOwnerWxId(snsInfo)?.trim().orEmpty()
        // 库里还躺着「推荐/陌生人」动态（userName 形如 v3_xxx@stranger）：微信不接受对它们的点赞，
        // 每轮都会回一条「点赞发送失败」。这条过滤和「主库 no such table」都是 dev 基线上另补的修复。
        if (owner.endsWith("@stranger")) {
            WeLogger.d(TAG, "processSnsInfo: skipping stranger/ad moments owner=$owner")
            return
        }
        WeLogger.d(TAG, "processSnsInfo: source=$source, owner=$owner, isTarget=${isTarget(owner)}")
        if (!isTarget(owner)) return
        if (owner == WeApi.selfWxId) return

        if (source == "visible") {
            // 广告位只被「拦截朋友圈广告」设成 GONE 隐藏，SnsInfo 行仍在列表里，可见路径照样会遍历到它。
            // 不跳过就会对这条隐藏广告每次滚动都发一次注定失败的写库（al.opt saved=false / writeSnsInfo failed）。
            if (WeMomentsApi.isAd(snsInfo)) {
                return
            }
            // 可见项路径其余判定保持原样（该模式已验证有效，不改行为）。
            if (WeMomentsApi.isDeleted(snsInfo)) {
                WeLogger.d(TAG, "processSnsInfo: skipping deleted moments for owner=$owner")
                return
            }
        } else {
            // 缓存/DB 行不再用 isDeadSource 判死（会把正常缓存行误判成已删）。
            // 四门控：广告 / 已死条目 / 上传中 / 来源不完整，任一命中即跳过。
            val skipReason = when {
                WeMomentsApi.isAd(snsInfo) -> "ad"
                WeMomentsApi.isDieItem(snsInfo) -> "dieItem"
                WeMomentsApi.isWaitPost(snsInfo) -> "waitPost"
                !WeMomentsApi.isSourceExist(snsInfo, 2) -> "srcNotExist"
                else -> null
            }
            if (skipReason != null) {
                if (skipReason != "ad") {
                    WeLogger.i(TAG, "al.skip owner=$owner reason=$skipReason source=$source")
                }
                return
            }
        }

        val snsTableId = WeMomentsApi.getSnsTableId(snsInfo) ?: run {
            WeLogger.w(TAG, "processSnsInfo: failed to get snsTableId for owner=$owner")
            return
        }

        val snsId = snsTableId.removePrefix("sns_table_").toLongOrNull()
        if (skipInterceptedMoment(snsId, snsInfo, source)) {
            return
        }

        WeLogger.d(TAG, "processSnsInfo: processing snsTableId=$snsTableId, owner=$owner, source=$source")

        // 会话级去重只保留给可见项路径；后台增量不再永久去重：
        // likeFlag 本身即判重依据，失败行被下次刷新覆盖回 0 后自然重试（30s 节流防狂刷）。
        if (source == "visible" && snsTableId in handledSnsIds) return
        val action = currentAction
        val liked = WeMomentsApi.isLiked(snsInfo)
        if (action == ACTION_LIKE && liked) {
            if (source == "visible") handledSnsIds.add(snsTableId)
            return
        }
        if (action == ACTION_UNLIKE && !liked) {
            if (source == "visible") handledSnsIds.add(snsTableId)
            return
        }
        if (!canAttempt(snsTableId)) return

        val result = sendWithDelay {
            val latestSnsInfo = snsId?.let { WeMomentsApi.getSnsInfoBySnsId(it) }
            if (skipInterceptedMoment(snsId, latestSnsInfo ?: snsInfo, source)) return@sendWithDelay null

            val latestOwner = WeMomentsApi.getOwnerWxId(snsInfo)?.trim().orEmpty()
            if (!isTarget(latestOwner) || latestOwner == WeApi.selfWxId) {
                WeMomentsApi.ActionResult(success = true, sent = false, message = "target skipped")
            } else if (source == "visible" && WeMomentsApi.isDeleted(snsInfo)) {
                WeMomentsApi.ActionResult(success = true, sent = false, message = "deleted/recalled")
            } else {
                val latestLiked = WeMomentsApi.isLiked(snsInfo)
                when {
                    action == ACTION_LIKE && latestLiked ->
                        WeMomentsApi.ActionResult(success = true, sent = false, message = "already liked")

                    action == ACTION_UNLIKE && !latestLiked ->
                        WeMomentsApi.ActionResult(success = true, sent = false, message = "already unliked")

                    action == ACTION_UNLIKE ->
                        WeMomentsApi.unlike(snsInfo)

                    currentMode == MODE_ALL_LOADED && optimisticEnabled ->
                        optimisticLike(snsInfo)

                    else -> WeMomentsApi.like(snsInfo)
                }
            }
        }
        if (result == null) return
        if (source == "visible" && result.success) handledSnsIds.add(snsTableId)
        // 日志只记事实三态，不把 success 当服务端受理判据（原生方法是 void，返回 null 不代表失败）。
        WeLogger.i(TAG, "al.act $source action=${actionLabel(action)} sns=$snsTableId owner=$owner sent=${result.sent} msg=${result.message}")
        if (!result.success) {
            result.error?.let { WeLogger.w(TAG, "al.act error sns=$snsTableId", it) }
        }
    }

    /**
     * 乐观置位（仅后台全量模式）：先把 likeFlag 置 1 并整行写回存储，成功后才发原生请求。
     * 写回失败则回滚为 0 且不发请求。服务端若拒绝，下一次时间线刷新会把 likeFlag 覆盖回 0，
     * 该行重新满足扫描条件，形成天然重试；界面不会出现永久假赞。
     */
    private fun optimisticLike(snsInfo: Any): WeMomentsApi.ActionResult {
        // 全量模式下可见项（ImproveSnsInfo 包装）也会走这里：直读字段失败时回退 getSnsTableId（内部会解包）。
        val snsId = snsInfo.reflekt().firstFieldOrNull { name = "field_snsId"; superclass() }
            ?.get()?.let { (it as? Number)?.toLong() }
            ?: WeMomentsApi.getSnsTableId(snsInfo)?.toLongOrNull() ?: 0L
        if (snsId == 0L) {
            return WeMomentsApi.ActionResult(success = false, sent = false, message = "snsId unavailable for optimistic like")
        }
        if (!WeMomentsApi.setLikeFlag(snsInfo, 1)) {
            WeMomentsApi.setLikeFlag(snsInfo, 0)
            WeLogger.w(TAG, "al.opt sns=$snsId local=set-fail rollback")
            return WeMomentsApi.ActionResult(success = false, sent = false, message = "setLikeFlag failed")
        }
        val saved = WeMomentsApi.writeSnsInfo(snsId, snsInfo)
        if (!saved) {
            WeMomentsApi.setLikeFlag(snsInfo, 0)
            WeLogger.w(TAG, "al.opt sns=$snsId local=1 saved=false rollback")
            return WeMomentsApi.ActionResult(success = false, sent = false, message = "writeSnsInfo failed")
        }
        WeLogger.i(TAG, "al.opt sns=$snsId local=1 saved=true")
        // 必须 forceLike：like() 见到 likeFlag != 0 会直接短路返回 already liked。
        return WeMomentsApi.forceLike(snsInfo)
    }


    private fun canAttempt(snsTableId: String): Boolean {
        synchronized(lastAttemptAt) {
            val now = System.currentTimeMillis()
            val last = lastAttemptAt[snsTableId] ?: 0L
            if (now - last < RETRY_INTERVAL_MS) return false
            lastAttemptAt[snsTableId] = now
            return true
        }
    }

    private fun processSnsInfoAsync(snsInfo: Any, source: String) {
        thread(name = "AutoLikeMomentThread") {
            processSnsInfo(snsInfo, source)
        }
    }

    private fun skipInterceptedMoment(snsId: Long?, snsInfo: Any, source: String): Boolean {
        val recorded = snsId != null && AntiMomentsDelete.wasIntercepted(WeApi.selfWxId, snsId)
        if (!recorded && !isIntercepted(snsInfo)) return false
        if (snsId != null) logInterceptedSkip(snsId, source)
        return true
    }

    private fun logInterceptedSkip(snsId: Long, source: String) {
        val key = Triple(WeApi.selfWxId, snsId, source)
        val first = synchronized(loggedInterceptedSkips) {
            loggedInterceptedSkips.put(key, Unit) == null
        }
        if (first) WeLogger.i(TAG, "al.skip sns=$snsId reason=intercepted source=$source")
    }

    private fun sendWithDelay(block: () -> WeMomentsApi.ActionResult?): WeMomentsApi.ActionResult? =
        synchronized(actionLock) {
            val delay = actionDelayMs
            if (delay > 0) {
                val wait = delay - (System.currentTimeMillis() - lastActionSentAt)
                if (wait > 0) Thread.sleep(wait)
            }

            val result = block()
            if (result?.sent == true) {
                lastActionSentAt = System.currentTimeMillis()
            }
            result
        }

    private fun actionLabel(action: Int): String =
        if (action == ACTION_UNLIKE) "unlike" else "like"

    private fun isTarget(wxId: String): Boolean {
        if (wxId.isBlank()) return false
        return if (momentsUseWhitelist) wxId in momentsWhitelist else wxId !in momentsBlacklist
    }

    private var currentMode by WePrefs.prefOption("moments_auto_like_mode", MODE_WHEN_SEEN)
    private var currentAction by WePrefs.prefOption("moments_auto_like_action", ACTION_LIKE)
    private var actionDelayMs by WePrefs.prefOption("moments_auto_like_action_delay_ms", 0L)

    /** 乐观置位：仅后台全量模式生效；默认开。关闭后只发请求、不置位，用于对照。 */
    private var optimisticEnabled by WePrefs.prefOption("moments_auto_like_optimistic", true)

    private var momentsUseWhitelist by WePrefs.prefOption("moments_use_whitelist", true)
    private var momentsWhitelist by WePrefs.prefOption("moments_whitelist", emptySet())
    private var momentsBlacklist by WePrefs.prefOption("moments_blacklist", emptySet())
}

@Composable
private fun ModeRow(
    title: String,
    summary: String,
    checked: Boolean,
    onClick: () -> Unit
) {
    ListItem(
        modifier = Modifier
            .clickable(onClick = onClick)
            .fillMaxWidth(),
        leadingContent = {
            RadioButton(
                selected = checked,
                onClick = null
            )
        },
        supportingContent = { Text(summary) },
        headlineContent = { Text(title) },
    )
}
