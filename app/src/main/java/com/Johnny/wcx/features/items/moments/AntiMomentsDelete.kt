package com.Johnny.wcx.features.items.moments

import android.content.ContentValues
import android.database.Cursor
import android.graphics.Rect
import android.os.SystemClock
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import com.Johnny.wcx.dexkit.abc.IResolveDex
import com.Johnny.wcx.dexkit.dsl.dexMethod
import com.Johnny.wcx.features.api.core.WeApi
import com.Johnny.wcx.features.api.core.WeDatabaseListenerApi
import com.Johnny.wcx.features.api.net.WeProtoData
import com.Johnny.wcx.features.api.ui.WeMomentsApi
import com.Johnny.wcx.features.core.Feature
import com.Johnny.wcx.features.core.SwitchFeature
import com.Johnny.wcx.preferences.WePrefs
import com.Johnny.wcx.ui.utils.findViewWhich
import com.Johnny.wcx.ui.utils.rootView
import com.Johnny.wcx.utils.HostInfo
import com.Johnny.wcx.utils.WeLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import dev.ujhhgtg.reflekt.reflekt
import com.tencent.mm.protocal.protobuf.SnsObject
import com.tencent.mm.plugin.sns.ui.improve.ImproveSnsTimelineUI
import com.tencent.mm.view.recyclerview.WxRecyclerView
import java.util.Collections
import java.util.WeakHashMap
import java.lang.reflect.Proxy

/** 保留收到删除通知前已能查看的他人动态。 */
@Feature(name = "朋友圈防撤回", categories = ["朋友圈"], description = "拦截他人朋友圈删除并添加标记")
object AntiMomentsDelete : SwitchFeature(), IResolveDex,
    WeDatabaseListenerApi.IInsertListener,
    WeDatabaseListenerApi.IUpdateListener,
    WeDatabaseListenerApi.IQueryListener,
    WeDatabaseListenerApi.IDeleteFilter {

    private const val TAG = "AntiMomentsDelete"
    private const val TBL_SNS_INFO = "SnsInfo"
    internal const val WECHAT_8080_BUILD = 3220L
    const val INTERCEPT_MARKER = "[拦截删除]"
    private const val INVISIBLE_MARKER = "[已不可见]"

    private val methodSyncDeleteMoment by dexMethod(allowFailure = true) {
        searchPackages("com.tencent.mm.plugin.sns.model")
        matcher {
            paramCount = 6
            returnType("boolean")
            usingEqStrings("processSnsDelAction", "com.tencent.mm.plugin.sns.model.NetSceneSnsSync")
        }
    }

    private val interceptedIdsLock = Any()
    // 删除回调可能处在写事务内，只读取之前取得的作者。
    private val momentAuthors = LruCache<Pair<String, Long>, String>(512)
    private val recentTimelineRows = LruCache<Pair<String, Long>, Long>(512)
    private val shownTimelineRows = LruCache<Pair<String, Long>, Long>(32)
    private val observedLists = Collections.newSetFromMap(WeakHashMap<ViewGroup, Boolean>())
    private val watchedTimelineRows = LruCache<Pair<String, Long>, Boolean>(64)
    private val detailAttempts = LruCache<Pair<String, Long>, Long>(128)
    private val visibleDetailRetries = LruCache<Pair<String, Long>, Boolean>(128)
    private val accountDetailAttempts = LruCache<String, Long>(8)
    private var requestDetailProbe: ((String, Long) -> Unit)? = null
    private val timelineSelect = Regex(
        """^\s*SELECT\s+(?:[\w.*]+\s*,\s*)*[\w.*]+\s+FROM\s+SnsInfo\s+WHERE\s*(\(\s*sourceType\s*&\s*2\s*!=\s*0\s*\))""",
        RegexOption.IGNORE_CASE,
    )
    private val clearTimelineSourceSql = Regex(
        """^(\s*UPDATE\s+SnsInfo\s+SET\s+sourceType\s*=\s*sourceType\s*&\s*)-3(?=\s+WHERE\b)""",
        RegexOption.IGNORE_CASE,
    )
    private val snsIdSelection = Regex("""^\s*snsId\s*=\s*\?\s*$""", RegexOption.IGNORE_CASE)
    private val timelineRefresh = ThreadLocal<TimelineRefresh>()
    private const val MAX_REFRESH_ROWS = 24

    private class TimelineRefresh(val account: String) {
        val before = linkedMapOf<Long, Int>()
        var responseIds: Set<Long>? = null
        val returned = mutableSetOf<Long>()
        var pageObserved = false
        var sourceMask: Int? = null
        val mergeOutcomes = mutableMapOf<Long, Boolean>()
        val missingVisibleIds = mutableSetOf<Long>()
    }

    private data class VisibleCard(val marker: Boolean, val sourceType: Int?)

    private fun interceptedIdsKey(wxId: String) = "moments_intercepted_sns_ids_$wxId"

    private fun retainedTimelineKey(wxId: String) = "moments_retained_timeline_ids_$wxId"

    private fun retainedTimelineIds(wxId: String): Set<String> =
        synchronized(interceptedIdsLock) { WePrefs.getStringSetOrDef(retainedTimelineKey(wxId), emptySet()) }

    private fun recordRetainedTimeline(wxId: String, snsId: Long) {
        runCatching {
            synchronized(interceptedIdsLock) {
                val key = retainedTimelineKey(wxId)
                val ids = WePrefs.getStringSetOrDef(key, emptySet())
                if (ids.size >= 512) {
                    // 仅保存有时间线来源位的最近拦截记录，保持清理 SQL 的大小有界。
                    WePrefs.putStringSet(key, ids.asSequence().mapNotNull(String::toLongOrNull)
                        .sortedByDescending { it.toULong() }.take(511).map(Long::toString).toSet() + snsId.toString())
                } else if (snsId.toString() !in ids) {
                    WePrefs.putStringSet(key, ids + snsId.toString())
                }
            }
        }.onFailure { WeLogger.w(TAG, "保存动态时间线来源失败 snsId=$snsId", it) }
    }

    internal fun wasIntercepted(wxId: String, snsId: Long): Boolean {
        if (wxId.isBlank() || snsId == 0L) return false
        return synchronized(interceptedIdsLock) {
            snsId.toString() in WePrefs.getStringSetOrDef(interceptedIdsKey(wxId), emptySet())
        }
    }

    private fun invisibleIdsKey(wxId: String) = "moments_invisible_sns_ids_$wxId"

    private fun markerFor(wxId: String, snsId: Long): String = synchronized(interceptedIdsLock) {
        if (snsId.toString() in WePrefs.getStringSetOrDef(invisibleIdsKey(wxId), emptySet())) {
            INVISIBLE_MARKER
        } else INTERCEPT_MARKER
    }

    private fun recordIntercepted(wxId: String, snsIds: Collection<Long>, marker: String = INTERCEPT_MARKER) {
        if (wxId.isBlank() || snsIds.isEmpty()) return
        runCatching {
            synchronized(interceptedIdsLock) {
                val key = interceptedIdsKey(wxId)
                val previous = WePrefs.getStringSetOrDef(key, emptySet())
                val ids = snsIds.filter { it != 0L }.map(Long::toString)
                val invisibleKey = invisibleIdsKey(wxId)
                val invisible = WePrefs.getStringSetOrDef(invisibleKey, emptySet())
                val updatedInvisible = if (marker == INVISIBLE_MARKER) invisible + ids else invisible - ids.toSet()
                if (updatedInvisible != invisible) WePrefs.putStringSet(invisibleKey, updatedInvisible)
                val updated = previous + ids
                if (updated.size != previous.size) WePrefs.putStringSet(key, updated)
            }
        }.onFailure { WeLogger.w(TAG, "failed to persist intercepted snsIds=$snsIds", it) }
    }

    /** 同一条删除的重复日志节流（微信会重试删除）。 */
    private val confirmedDeleteNotices = LruCache<Pair<String, Long>, Long>(128)
    private val readbackScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val deleteLoggedAt = mutableMapOf<String, Long>()

    override fun onEnable() {
        WeDatabaseListenerApi.addListener(this, modifiesUpdateValues = true)
        if (HostInfo.versionCode != WECHAT_8080_BUILD) return
        if (methodSyncDeleteMoment.isPlaceholder) {
            WeLogger.w(TAG, "微信 8.0.80 动态删除通知入口未找到")
            return
        }
        methodSyncDeleteMoment.hookBefore {
            val snsId = args.getOrNull(2) as? Long ?: return@hookBefore
            if (retainSyncedMoment(snsId)) result = true
        }
        installTimelineSourceProtection()
        installTimelineObservation()
        installTimelineRefreshTrace()
        installDetailProbe()
        installSnsDispatchTrace()
        installOwnDeleteResultTrace()
        WeLogger.i(TAG, "已安装动态删除通知：${methodSyncDeleteMoment.method.name}")
    }

    private fun installSnsDispatchTrace() {
        val loader = methodSyncDeleteMoment.method.declaringClass.classLoader
        val handles = runCatching {
            val dispatch = Class.forName("com.tencent.mm.plugin.sns.model.c3", false, loader)
            val envelope = Class.forName("gd5.tf6", false, loader)
            val command = Class.forName("gd5.n60", false, loader)
            val encoded = Class.forName("gd5.p26", false, loader)
            val bytes = Class.forName("com.tencent.mm.protobuf.g", false, loader)
            val callback = dispatch.getDeclaredMethod("run")
            val constructor = envelope.getDeclaredConstructor()
            val parse = envelope.getMethod("parseFrom", ByteArray::class.java)
            val dispatchCommand = dispatch.getDeclaredField("d").apply { isAccessible = true }
            val commandPayload = command.getDeclaredField("e").apply { isAccessible = true }
            val payloadBytes = encoded.getDeclaredField("f").apply { isAccessible = true }
            val unwrap = bytes.getMethod("f")
            val snsIdField = envelope.getDeclaredField("d").apply { isAccessible = true }
            val actionField = envelope.getDeclaredField("f").apply { isAccessible = true }
            val actionClass = actionField.type
            val typeField = actionClass.getDeclaredField("h").apply { isAccessible = true }
            val commentIdField = actionClass.getDeclaredField("p").apply { isAccessible = true }
            callback.hookBefore {
                runCatching {
                    val payload = commandPayload.get(dispatchCommand.get(thisObject)) ?: return@runCatching
                    val raw = unwrap.invoke(payloadBytes.get(payload)) as? ByteArray ?: return@runCatching
                    val decoded = parse.invoke(constructor.newInstance(), raw) ?: return@runCatching
                    val action = actionField.get(decoded) ?: return@runCatching
                    val type = typeField.getInt(action)
                    val id = snsIdField.getLong(decoded)
                    val comment = commentIdField.getInt(action)
                    // type 9 -> L，type 11 -> R。保留相邻动作便于发现宿主选择其他分支。
                    val account = WeApi.selfWxId
                    if (isActive && type == 11 && id != 0L && id != Long.MAX_VALUE) {
                        if (account.isNotBlank()) confirmedDeleteNotices.put(account to id, SystemClock.elapsedRealtime())
                    }
                    if (id != 0L && (type in 9..17 || shownTimelineRows.get(account to id) != null)) {
                        logThrottled("dispatch:$type:$id:$comment",
                            "朋友圈同步分发 type=$type snsId=$id commentId=$comment")
                    }
                }.onFailure {
                    logThrottled("dispatch-read", "朋友圈同步分发诊断读取失败: ${it.javaClass.simpleName}")
                }
            }
        }
        handles.onSuccess { WeLogger.i(TAG, "已安装朋友圈同步分发诊断") }
            .onFailure { WeLogger.w(TAG, "未能安装朋友圈同步分发诊断: ${it.javaClass.simpleName}") }
    }

    private fun installOwnDeleteResultTrace() {
        val loader = methodSyncDeleteMoment.method.declaringClass.classLoader
        runCatching {
            val operation = Class.forName("com.tencent.mm.plugin.sns.model.r2", false, loader)
            val request = Class.forName("com.tencent.mm.network.y0", false, loader)
            val operationType = operation.getDeclaredField("f").apply { isAccessible = true }
            val snsId = operation.getDeclaredField("g").apply { isAccessible = true }
            val int = Int::class.javaPrimitiveType
            operation.getDeclaredMethod("onGYNetEnd", int, int, int,
                String::class.java, request, ByteArray::class.java).hookBefore {
                if (!isActive || operationType.getInt(thisObject) != 1) return@hookBefore
                val id = snsId.getLong(thisObject)
                val errorType = args[1]
                val errorCode = args[2]
                // 记录发起侧的服务端回执，便于按同一 ID 对照另一账号的时间线。
                logThrottled("own-delete-result:$id:$errorType:$errorCode",
                    "朋友圈删除操作回执 snsId=$id errType=$errorType errCode=$errorCode")
            }
        }.onFailure { WeLogger.w(TAG, "未能安装朋友圈删除操作回执诊断", it) }
    }

    private fun snsExecSqlMethod(): java.lang.reflect.Method? {
        val method = AntiMomentCommentsDelete.snsExecSqlMethod()
        if (method == null || method.declaringClass.name != "com.tencent.mm.plugin.sns.storage.r2" ||
            method.name != "A" || !method.parameterTypes.contentEquals(arrayOf(String::class.java, String::class.java))
        ) {
            return null
        }
        return method
    }

    private fun installTimelineObservation() {
        val callback = ImproveSnsTimelineUI::class.reflekt().firstMethodOrNull { name = "onResume"; parameters() }
        callback?.hookAfter {
            val activity = thisObject as? ImproveSnsTimelineUI ?: return@hookAfter
            val root = activity.rootView
            for (delay in listOf(0L, 400L, 1_500L)) root.postDelayed({
                if (!isActive) return@postDelayed
                val list = root.findViewWhich<ViewGroup> { it is WxRecyclerView } ?: return@postDelayed
                if (!observedLists.add(list)) return@postDelayed
                var lastAccount = ""
                val visibleCards = mutableMapOf<Long, VisibleCard>()
                val readVisible = Runnable {
                    val account = WeApi.selfWxId
                    if (isActive && account.isNotBlank() && list.isAttachedToWindow && list.isShown) {
                        if (lastAccount != account) visibleCards.clear()
                        lastAccount = account
                        observeVisibleTimeline(list, account, visibleCards)
                    }
                }
                val scan = {
                    list.removeCallbacks(readVisible)
                    list.postDelayed(readVisible, 150L)
                }
                list.viewTreeObserver.addOnGlobalLayoutListener { scan() }
                list.viewTreeObserver.addOnScrollChangedListener { scan() }
                list.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) { scan() }
                    override fun onViewDetachedFromWindow(v: View) {
                        list.removeCallbacks(readVisible)
                        visibleCards.clear()
                    }
                })
                readVisible.run()
            }, delay)
        }
        val dbClass = snsExecSqlMethod()?.declaringClass ?: return
        for (method in dbClass.declaredMethods.filter {
            it.name in setOf("B", "f") && Cursor::class.java.isAssignableFrom(it.returnType) &&
                it.parameterTypes.firstOrNull() == String::class.java
        }) method.hookAfter {
            val sql = args.getOrNull(0) as? String ?: return@hookAfter
            if (!timelineSelect.containsMatchIn(sql)) return@hookAfter
            val cursor = result as? Cursor ?: return@hookAfter
            traceTimelineCursor(cursor)
        }
    }

    private fun observeVisibleTimeline(
        list: ViewGroup, account: String, previous: MutableMap<Long, VisibleCard>,
    ) {
        val now = SystemClock.elapsedRealtime()
        val bounds = Rect()
        val visible = mutableMapOf<Long, VisibleCard>()
        for (i in 0 until list.childCount) {
            val view = list.getChildAt(i)
            if (!view.isShown || !view.getLocalVisibleRect(bounds)) continue
            runCatching {
                val info = AutoMomentsBase.locateTimelineSnsInfo(view) ?: return@runCatching
                val owner = WeMomentsApi.getOwnerWxId(info)
                if (owner.isNullOrBlank() || owner == account) return@runCatching
                val id = WeMomentsApi.getSnsNumericId(info)?.takeIf { it != 0L && it != Long.MAX_VALUE }
                    ?: return@runCatching
                momentAuthors.put(account to id, owner)
                if (shownTimelineRows.put(account to id, now) == null) {
                    WeLogger.i(TAG, "朋友圈首页已展示 snsId=$id")
                }
                if (watchedTimelineRows.get(account to id) == true) {
                    val card = VisibleCard(hasInterceptMarker(WeMomentsApi.getContent(info)), readSourceType(info))
                    visible[id] = card
                    if (previous[id] != card) {
                        WeLogger.i(TAG, "朋友圈卡片已显示 snsId=$id marker=${card.marker} sourceType=${card.sourceType}")
                    }
                }
            }.onFailure { logThrottled("timeline-view", "朋友圈首页读取失败：${it.javaClass.simpleName}") }
        }
        for (id in previous.keys - visible.keys) {
            WeLogger.i(TAG, "朋友圈卡片离开可见区域 snsId=$id")
        }
        previous.clear()
        previous.putAll(visible)
    }

    private fun traceTimelineCursor(cursor: Cursor) {
        val account = WeApi.selfWxId
        val shown = shownTimelineRows.snapshot().entries.filter { it.key.first == account }
            .sortedByDescending { it.value }.take(8).map { it.key.second }
        if (shown.isEmpty()) return
        runCatching {
            val column = cursor.getColumnIndex("snsId")
            if (column < 0) return
            val found = mutableSetOf<Long>()
            val position = cursor.position
            var exhausted = false
            try {
                for (i in 0 until 96) {
                    if (!cursor.moveToPosition(i)) {
                        exhausted = true
                        break
                    }
                    val id = cursor.getLong(column)
                    if (id in shown) found += id
                    if (found.size == shown.size) break
                }
            } finally {
                cursor.moveToPosition(position)
            }
            val key = "timeline-query:$shown:$found:$exhausted"
            if (!logThrottled(key, "朋友圈首页查询 snsIds=$shown returned=$found exhausted=$exhausted")) return
            readbackScope.launch {
                if (!isActive || WeApi.selfWxId != account) return@launch
                val rows = WeMomentsApi.querySnsDb(
                    "SELECT snsId,sourceType FROM SnsInfo WHERE snsId IN (${shown.joinToString()})"
                ).associate { it["snsId"] to it["sourceType"] }
                WeLogger.i(TAG, "朋友圈首页查询后本地状态 " + shown.joinToString { "$it:${rows[it] ?: "missing_or_unreadable"}" })
            }
        }.onFailure { logThrottled("timeline-cursor", "朋友圈首页查询读取失败：${it.javaClass.simpleName}") }
    }

    private fun installTimelineRefreshTrace() {
        val loader = methodSyncDeleteMoment.method.declaringClass.classLoader
        runCatching {
            val response = Class.forName("gd5.gj6", false, loader)
            val networkRequest = Class.forName("com.tencent.mm.network.y0", false, loader)
            val timeline = Class.forName("com.tencent.mm.plugin.sns.model.l3", false, loader)
            val alternate = Class.forName("com.tencent.mm.plugin.sns.model.v2", false, loader)
            val merge = Class.forName("com.tencent.mm.plugin.sns.model.w5", false, loader)
            val storage = Class.forName("com.tencent.mm.plugin.sns.storage.f2", false, loader)
            val idField = SnsObject::class.java.getDeclaredField("Id").apply { isAccessible = true }
            val responseObjects = response.getDeclaredField("f").apply { isAccessible = true }
            val callbacks = listOf(
                timeline.getDeclaredMethod("J", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                    String::class.java, response),
                alternate.getDeclaredMethod("onGYNetEnd", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType, String::class.java, networkRequest, ByteArray::class.java),
            )
            val snsInfo = Class.forName("com.tencent.mm.plugin.sns.storage.SnsInfo", false, loader)
            merge.getDeclaredMethod("o", snsInfo, SnsObject::class.java,
                String::class.java, Int::class.javaPrimitiveType).hookAfter {
                val trace = timelineRefresh.get() ?: return@hookAfter
                val item = args.getOrNull(1) as? SnsObject ?: return@hookAfter
                val id = idField.getLong(item)
                val outcome = result as? Long ?: return@hookAfter
                trace.mergeOutcomes[id] = outcome != 0L
            }
            merge.getDeclaredMethod("h", String::class.java, Int::class.javaPrimitiveType,
                java.util.LinkedList::class.java, String::class.java).hookBefore {
                val trace = timelineRefresh.get() ?: return@hookBefore
                val objects = args.getOrNull(2) as? List<*> ?: return@hookBefore
                trace.pageObserved = true
                trace.sourceMask = args.getOrNull(1) as? Int
                trace.returned.clear()
                trace.mergeOutcomes.clear()
                for (item in objects.filterIsInstance<SnsObject>()) {
                    trace.returned += idField.getLong(item)
                }
            }
            val traceKey = "wcx.moments.timelineRefresh"
            for (callback in callbacks) {
                // Hook 桥按回调实例隔离 extra，开始和结束必须由同一个实例处理。
                registerUnhook(XposedBridge.hookMethod(callback, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) = executeHookAction(param) {
                        if (!isActive) return@executeHookAction
                        val account = WeApi.selfWxId
                        if (account.isBlank()) return@executeHookAction
                        val current = timelineRefresh.get()
                        val trace = current ?: TimelineRefresh(account)
                        val payload = args.getOrNull(3)
                        if (response.isInstance(payload)) {
                            trace.responseIds = (responseObjects.get(payload) as? List<*>)
                                ?.filterIsInstance<SnsObject>()?.mapTo(mutableSetOf()) { idField.getLong(it) }
                        }
                        if (current == null) {
                            setObjectExtra(traceKey, trace)
                            timelineRefresh.set(trace)
                        }
                    }

                    override fun afterHookedMethod(param: MethodHookParam) = executeHookAction(param) {
                        val trace = getObjectExtra(traceKey) as? TimelineRefresh ?: return@executeHookAction
                        timelineRefresh.remove()
                        if (isActive && WeApi.selfWxId == trace.account) {
                            scheduleDetailProbe(trace)
                            logTimelineRefresh(trace)
                        }
                    }
                }))
            }
            val ownDeleteKey = "wcx.moments.ownDeleteId"
            val delete = storage.getDeclaredMethod("delete", Long::class.javaPrimitiveType)
            registerUnhook(XposedBridge.hookMethod(delete, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) = executeHookAction(param) {
                    val id = args.getOrNull(0) as? Long ?: return@executeHookAction
                    val account = WeApi.selfWxId
                    if (account.isBlank()) return@executeHookAction
                    val info = WeMomentsApi.getSnsInfoBySnsId(id)
                    if (WeMomentsApi.getOwnerWxId(info) == account) setObjectExtra(ownDeleteKey, id)
                }

                override fun afterHookedMethod(param: MethodHookParam) = executeHookAction(param) {
                    val id = getObjectExtra(ownDeleteKey) as? Long ?: return@executeHookAction
                    if (result == true) WeLogger.i(TAG, "本账号动态已从本地删除 snsId=$id")
                }
            }))
        }.onSuccess { WeLogger.i(TAG, "已安装朋友圈时间线刷新诊断") }
            .onFailure { WeLogger.w(TAG, "未能安装朋友圈时间线刷新诊断", it) }
    }

    private fun installDetailProbe() {
        val loader = methodSyncDeleteMoment.method.declaringClass.classLoader
        requestDetailProbe = runCatching<((String, Long) -> Unit)> {
            val cgi = Class.forName("tj4.a", false, loader)
            val cgiBase = Class.forName("com.tencent.mm.modelbase.i", false, loader)
            val callback = Class.forName("ov5.a", false, loader)
            val callResult = Class.forName("com.tencent.mm.modelbase.f", false, loader)
            val response = Class.forName("gd5.zh6", false, loader)
            val constructor = cgi.getDeclaredConstructor(Long::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType, Boolean::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                Class.forName("kotlin.jvm.internal.j", false, loader))
            val start = cgiBase.getMethod("k")
            val listen = start.returnType.getMethod("K", callback)
            val finish = cgiBase.getMethod("dead")
            val errType = callResult.getField("a")
            val errCode = callResult.getField("b")
            val body = callResult.getField("d")
            val completedCgi = callResult.getField("f")
            val objectField = response.getField("d")
            val cannotSeeReason = response.getField("e")
            val objectId = SnsObject::class.java.getField("Id")
            val hostUnit = Class.forName("pa6.f0", false, loader).getField("a").get(null)
            val query: (String, Long) -> Unit = { account, id ->
                // 使用微信自身的详情 CGI，关闭阅读计数。直接观察返回，避免走详情页的写库逻辑。
                val request = constructor.newInstance(id, 0, false, false, 14, null)
                val handler = Proxy.newProxyInstance(loader, arrayOf(callback)) { proxy, method, params ->
                    when (method.name) {
                        "call" -> {
                            val result = params?.firstOrNull()
                            if (result != null) {
                                runCatching {
                                    if (isActive && WeApi.selfWxId == account) {
                                        val payload = body.get(result)?.takeIf(response::isInstance)
                                        val item = payload?.let(objectField::get)
                                        val returnedId = item?.let(objectId::getLong)
                                        val reason = payload?.let(cannotSeeReason::getInt)
                                        val type = errType.getInt(result)
                                        val code = errCode.getInt(result)
                                        WeLogger.i(TAG, "朋友圈详情诊断回执 snsId=$id errType=$type " +
                                            "errCode=$code canNotSeeReason=$reason responseId=$returnedId")
                                        if (type == 4 && code == -2 && returnedId == 0L) {
                                            retainAfterDetailCheck(account, id, INTERCEPT_MARKER)
                                        } else if (type == 0 && code == 0 && reason == 3 && returnedId == 0L) {
                                            retainAfterDetailCheck(account, id, INVISIBLE_MARKER)
                                        } else if (type == 0 && code == 0 && reason == 0 && returnedId == id) {
                                            // 首次查到原动态时，允许下一次刷新仍缺失后再查一次。
                                            val key = account to id
                                            if (visibleDetailRetries.get(key) == null) {
                                                visibleDetailRetries.put(key, true)
                                                detailAttempts.remove(key)
                                            }
                                        }
                                    }
                                }.onFailure { WeLogger.w(TAG, "朋友圈详情诊断解析失败 snsId=$id", it) }
                                runCatching {
                                    completedCgi.get(result)?.let { finish.invoke(it) }
                                }.onFailure { WeLogger.w(TAG, "朋友圈详情诊断收尾失败 snsId=$id", it) }
                            }
                            hostUnit
                        }
                        "hashCode" -> System.identityHashCode(proxy)
                        "equals" -> proxy === params?.firstOrNull()
                        "toString" -> "朋友圈详情诊断"
                        else -> null
                    }
                }
                listen.invoke(start.invoke(request), handler)
            }
            query
        }.onFailure { WeLogger.w(TAG, "未能安装朋友圈详情诊断", it) }.getOrNull()
    }

    private fun retainAfterDetailCheck(account: String, id: Long, marker: String) {
        readbackScope.launch(Dispatchers.Main) {
            if (!isActive || WeApi.selfWxId != account || wasIntercepted(account, id)) return@launch
            if (shownTimelineRows.get(account to id) == null) return@launch
            val info = WeMomentsApi.getSnsInfoBySnsId(id) ?: return@launch
            val owner = WeMomentsApi.getOwnerWxId(info)
            if (owner.isNullOrBlank() || owner == account || readSourceType(info)?.and(2) != 0) return@launch
            if (WeMomentsApi.getContent(info)?.isNotEmpty() != true) return@launch
            // 确认动态已删除或不可见后，复用现有本地留存，并保存对应的显示标识。
            recordRetainedTimeline(account, id)
            recordIntercepted(account, listOf(id), marker)
            markRetainedMoment(account, id, info)
        }
    }

    private fun scheduleDetailProbe(trace: TimelineRefresh) {
        val query = requestDetailProbe ?: return
        if (!isActive || trace.missingVisibleIds.isEmpty()) return
        val account = trace.account
        readbackScope.launch(Dispatchers.Main) {
            delay(850L)
            if (!isActive || WeApi.selfWxId != account) return@launch
            val now = SystemClock.elapsedRealtime()
            if (accountDetailAttempts.get(account)?.let { now - it < 15_000L } == true) return@launch
            // 每批只查最新的缺失动态，给自然刷新留出恢复时间，避免反复查询历史记录。
            val id = trace.missingVisibleIds.sortedByDescending { it.toULong() }.firstOrNull { candidate ->
                val attempted = detailAttempts.get(account to candidate)
                (attempted == null || now - attempted >= 5 * 60_000L) && !wasIntercepted(account, candidate) &&
                    WeMomentsApi.getSnsInfoBySnsId(candidate)?.let(::readSourceType)?.and(2) == 0
            } ?: return@launch
            accountDetailAttempts.put(account, now)
            detailAttempts.put(account to id, now)
            runCatching {
                query(account, id)
                WeLogger.i(TAG, "朋友圈详情诊断已发起 snsId=$id")
            }.onFailure { WeLogger.w(TAG, "朋友圈详情诊断发起失败 snsId=$id", it) }
        }
    }

    private fun sampleTimelineRows(sql: String, clear: MatchResult) {
        val trace = timelineRefresh.get() ?: return
        val remaining = MAX_REFRESH_ROWS - trace.before.size
        if (remaining <= 0) return
        // 复用宿主清理的行范围，只取最新的少量本地动态。
        val where = sql.substring(clear.range.last + 1).trimStart().drop(5).trim().removeSuffix(";")
        if (where.isBlank()) return
        val skipSeen = if (trace.before.isEmpty()) "" else " AND snsId NOT IN (${trace.before.keys.joinToString()})"
        val rows = WeMomentsApi.querySnsDb(
            "SELECT snsId,sourceType FROM SnsInfo WHERE ($where) AND userName != ?$skipSeen " +
                "ORDER BY createTime DESC,snsId DESC LIMIT $remaining",
            arrayOf(trace.account),
        )
        for (row in rows) {
            val id = row["snsId"] as? Long ?: continue
            val source = (row["sourceType"] as? Number)?.toInt() ?: continue
            trace.before[id] = source
            rememberTimelineRow(trace.account, id, source)
        }
    }

    private fun logTimelineRefresh(trace: TimelineRefresh) {
        if (trace.before.isEmpty()) return
        val current = WeMomentsApi.querySnsDb(
            "SELECT snsId,sourceType FROM SnsInfo WHERE snsId IN (${trace.before.keys.joinToString()})"
        ).associate { it["snsId"] to it["sourceType"] }
        val rows = trace.before.entries.joinToString(separator = " ") { (id, before) ->
            val returned = if (trace.pageObserved) (id in trace.returned).toString() else "unknown"
            "$id:$before->${current[id] ?: "missing_or_unreadable"},response=$returned"
        }
        WeLogger.i(TAG, "时间线刷新来源位抽样 $rows")
    }

    private fun installTimelineSourceProtection() {
        val method = snsExecSqlMethod() ?: run {
            WeLogger.w(TAG, "朋友圈来源位保护未安装：SQL 执行入口不匹配")
            return
        }
        method.hookBefore {
            if (args.getOrNull(0) != TBL_SNS_INFO) return@hookBefore
            val sql = args.getOrNull(1) as? String ?: return@hookBefore
            val clear = clearTimelineSourceSql.find(sql) ?: return@hookBefore
            sampleTimelineRows(sql, clear)
            val account = WeApi.selfWxId
            if (account.isBlank()) return@hookBefore
            // 批量清理可能早于单条写回。已有同 ID 的删除通知、作者和展示记录时，先登记保护。
            val now = SystemClock.elapsedRealtime()
            for ((key, receivedAt) in confirmedDeleteNotices.snapshot()) {
                val (ownerAccount, id) = key
                if (ownerAccount != account || now - receivedAt >= 60_000L) continue
                val author = momentAuthors.get(key)
                if (author.isNullOrBlank() || author == account) continue
                if (shownTimelineRows.get(key) == null && !wasRecentlyOnTimeline(account, id)) continue
                recordIntercepted(account, listOf(id))
                recordRetainedTimeline(account, id)
                confirmedDeleteNotices.remove(key)
                logThrottled("timeline-clear-confirmed:$id", "朋友圈批量清理前已登记删除留存 snsId=$id")
            }
            val ids = retainedTimelineIds(account).mapNotNull(String::toLongOrNull)
            if (ids.isEmpty()) return@hookBefore
            // 微信仍按原 WHERE 更新，只对已经拦截的动态保留来源位。
            val mask = "CASE WHEN snsId IN (${ids.joinToString()}) THEN -1 ELSE -3 END"
            args[1] = sql.replaceRange(clear.range, clear.groupValues[1] + mask)
            WeLogger.d(TAG, "朋友圈清理 SQL 保留已拦截动态的时间线来源位")
        }
        WeLogger.i(TAG, "已安装朋友圈来源位保护")
    }

    override fun onDisable() {
        WeDatabaseListenerApi.removeListener(this)
        momentAuthors.evictAll()
        recentTimelineRows.evictAll()
        shownTimelineRows.evictAll()
        confirmedDeleteNotices.evictAll()
        watchedTimelineRows.evictAll()
        synchronized(deleteLoggedAt) { deleteLoggedAt.clear() }
    }

    override fun onQuery(sql: String): String? {
        if (HostInfo.versionCode != WECHAT_8080_BUILD) return null
        val sourcePredicate = timelineSelect.find(sql)?.groups?.get(1) ?: return null
        val account = WeApi.selfWxId
        if (account.isBlank()) return null
        val ids = retainedTimelineIds(account).mapNotNull(String::toLongOrNull)
        if (ids.isEmpty()) return null
        // 保留宿主的分页、排序和其他筛选，只补回已确认拦截且曾进入时间线的 ID。
        return sql.replaceRange(sourcePredicate.range, "(sourceType & 2 != 0 OR snsId IN (${ids.joinToString()}))")
    }

    override fun onInsert(table: String, values: ContentValues) {
        if (table != TBL_SNS_INFO || HostInfo.versionCode != WECHAT_8080_BUILD) return
        val snsId = values.getAsLong("snsId") ?: return
        rememberTimelineRow(WeApi.selfWxId, snsId, values.getAsInteger("sourceType") ?: return)
    }

    private fun rememberTimelineRow(account: String, snsId: Long, sourceType: Int) {
        if (account.isNotBlank() && snsId != 0L && snsId != Long.MAX_VALUE && sourceType and 2 != 0) {
            recentTimelineRows.put(account to snsId, android.os.SystemClock.elapsedRealtime())
        }
    }

    private fun wasRecentlyOnTimeline(account: String, snsId: Long): Boolean {
        val observed = recentTimelineRows.get(account to snsId) ?: return false
        return android.os.SystemClock.elapsedRealtime() - observed < 10 * 60_000L
    }

    // ── update 路径 ───────────────────────────────────────────

    override fun onUpdate(
        table: String,
        values: ContentValues,
        whereClause: String?,
        whereArgs: Array<String>?,
        conflictAlgorithm: Int
    ) {
        try {
            when (table) {
                TBL_SNS_INFO -> handleSnsRecord(values, whereClause, whereArgs)
            }
        } catch (ex: Throwable) {
            WeLogger.e(TAG, "拦截处理异常", ex)
        }
    }

    private fun handleSnsRecord(values: ContentValues, whereClause: String?, whereArgs: Array<String>?) {
        val snsId = values.getAsLong("snsId") ?: singleSnsId(whereClause, whereArgs)
        val selfWxId = WeApi.selfWxId
        val author = values.getAsString("userName")
        if (snsId != null && snsId != 0L && selfWxId.isNotBlank() && !author.isNullOrBlank()) {
            momentAuthors.put(selfWxId to snsId, author)
        }
        val typeVal = values.get("type") as? Int
        // sourceType 缺失时按 0（服务端下发/他人内容）处理：
        // 之前要求它必须存在，微信只回写部分列时整类删除就被漏掉了。
        val sourceVal = values.getAsInteger("sourceType") ?: 0
        if (snsId != null && HostInfo.versionCode == WECHAT_8080_BUILD) {
            val key = selfWxId to snsId
            val observed = shownTimelineRows.get(key)
            val confirmed = confirmedDeleteNotices.get(key)?.let {
                SystemClock.elapsedRealtime() - it < 60_000L
            } == true
            val knownAuthor = author?.takeIf(String::isNotBlank) ?: momentAuthors.get(key)
            if (confirmed && selfWxId.isNotBlank() && !knownAuthor.isNullOrBlank() && knownAuthor != selfWxId &&
                values.containsKey("sourceType") && sourceVal and 2 == 0 &&
                (observed != null || wasRecentlyOnTimeline(selfWxId, snsId))
            ) {
                // 通知先到但当时查不到本地行时，等同一动态的写回确认作者，再恢复时间线位。
                recordIntercepted(selfWxId, listOf(snsId))
                recordRetainedTimeline(selfWxId, snsId)
                confirmedDeleteNotices.remove(key)
                WeLogger.i(TAG, "朋友圈删除通知与来源位写回匹配 snsId=$snsId source=$sourceVal")
            }
            if (observed != null && values.containsKey("sourceType") && sourceVal and 2 == 0 &&
                !confirmed && !wasIntercepted(selfWxId, snsId) && wasRecentlyOnTimeline(selfWxId, snsId)
            ) {
                val refresh = timelineRefresh.get()
                val pageContainsId = refresh?.takeIf { it.pageObserved }?.let { snsId in it.returned }
                if (refresh?.sourceMask == 2 && pageContainsId == false) {
                    watchedTimelineRows.put(key, true)
                    refresh.missingVisibleIds += snsId
                }
                val caller = Throwable().stackTrace.asSequence()
                    .filter { it.className.startsWith("com.tencent.mm.plugin.sns.") }
                    .take(5).joinToString(" > ") { "${it.className}.${it.methodName}" }
                logThrottled("timeline-source-loss:$snsId",
                    "朋友圈未确认的来源位清除 snsId=$snsId incomingSource=$sourceVal " +
                        "responseContainsId=${refresh?.responseIds?.contains(snsId)} " +
                        "pageContainsId=$pageContainsId sourceMask=${refresh?.sourceMask} " +
                        "mergeAccepted=${refresh?.mergeOutcomes?.get(snsId)} caller=$caller")
            }
            if (observed != null && values.containsKey("sourceType")) {
                logThrottled("timeline-update:$snsId:$sourceVal",
                    "朋友圈已展示动态写入 snsId=$snsId incomingSource=$sourceVal " +
                        "confirmedDelete=$confirmed timelineRefresh=${timelineRefresh.get() != null}")
            }
            rememberTimelineRow(selfWxId, snsId, sourceVal)
        }
        WeLogger.d(TAG, "update SnsInfo: type=$typeVal sourceType=$sourceVal keys=${values.keySet()}")

        val protectTimeline = values.containsKey("sourceType") && snsId != null && selfWxId.isNotBlank() &&
            snsId.toString() in retainedTimelineIds(selfWxId)
        if (protectTimeline && sourceVal and 2 == 0) {
            values.put("sourceType", sourceVal or 2)
        }
        val contentBytes = values.getAsByteArray("content")
        val alreadyIntercepted = contentBytes != null && snsId != null &&
            HostInfo.versionCode == WECHAT_8080_BUILD && wasIntercepted(selfWxId, snsId)
        val legacyUpdate = typeVal != null && typeVal in MomentsContentType.allTypeIds && sourceVal == 0
        if (!alreadyIntercepted && !legacyUpdate) return
        if (legacyUpdate && !protectTimeline) values.remove("sourceType")
        if (contentBytes == null) return

        val marker = if (alreadyIntercepted && snsId != null) markerFor(selfWxId, snsId) else INTERCEPT_MARKER
        val marked = markedContent(contentBytes, allowMissingDescription = alreadyIntercepted, marker = marker) ?: return
        values.put("content", marked)
        if (snsId != null && !alreadyIntercepted) recordIntercepted(selfWxId, listOf(snsId))
        WeLogger.i(TAG, "动态更新已添加拦截标识 snsId=$snsId")
    }

    private fun markRetainedMoment(account: String, snsId: Long, info: Any?) {
        if (info == null || !isActive || WeApi.selfWxId != account) return
        val owner = WeMomentsApi.getOwnerWxId(info)
        if (owner.isNullOrBlank() || owner == account) return
        val content = WeMomentsApi.getContent(info)?.takeUnless { it.isEmpty() } ?: return
        val marker = markerFor(account, snsId)
        val marked = markedContent(content, allowMissingDescription = true, marker = marker)
        val restoreTimeline = readSourceType(info)?.and(2) == 0 && snsId.toString() in retainedTimelineIds(account)
        if (marked == null && !restoreTimeline) return
        runCatching {
            val execSql = snsExecSqlMethod() ?: error("朋友圈 SQL 执行入口不可用")
            check(WeMomentsApi.replaceRetainedSnsFields(snsId, content, marked, restoreTimeline, execSql)) {
                "留存动态更新调用失败"
            }
            val row = WeMomentsApi.getSnsInfoBySnsId(snsId)
            val persisted = hasInterceptMarker(WeMomentsApi.getContent(row))
            val timeline = row?.let(::readSourceType)?.and(2) == 2
            WeLogger.i(TAG, "动态拦截回读 snsId=$snsId marker=$persisted sourceBit2=$timeline")
        }.onFailure {
            WeLogger.w(TAG, "动态拦截标识写入失败 snsId=$snsId", it)
        }
    }

    private fun retainSyncedMoment(snsId: Long): Boolean {
        if (snsId == 0L || snsId == Long.MAX_VALUE) return false
        val selfWxId = WeApi.selfWxId
        if (selfWxId.isBlank()) return false

        // 在通知处理开始前读取已存在的动态，数据库写回调中只用缓存。
        val info = WeMomentsApi.getSnsInfoBySnsId(snsId)
        val owner = WeMomentsApi.getOwnerWxId(info)?.takeIf(String::isNotBlank)
        val sourceType = info?.let(::readSourceType)
        val ownerRole = when (owner) {
            null -> "unknown"
            selfWxId -> "self"
            else -> "other"
        }
        logThrottled("sync-entry:$snsId",
            "动态删除入口 R snsId=$snsId row=${info != null} owner=$ownerRole sourceType=$sourceType")
        if (owner == null) {
            logThrottled("sync-missing:$snsId", "动态删除通知未匹配本地动态 snsId=$snsId")
            return false
        }
        momentAuthors.put(selfWxId to snsId, owner)
        if (owner == selfWxId) return false
        watchedTimelineRows.put(selfWxId to snsId, true)

        if (sourceType?.and(2) == 2 || shownTimelineRows.get(selfWxId to snsId) != null ||
            wasRecentlyOnTimeline(selfWxId, snsId)
        ) {
            recordRetainedTimeline(selfWxId, snsId)
        }
        recordIntercepted(selfWxId, listOf(snsId))
        if (logThrottled("sync:$snsId", "已阻止动态删除通知进入时间线移除流程 snsId=$snsId")) {
            scheduleSyncReadback(selfWxId, snsId)
        }
        return true
    }

    private fun readSourceType(info: Any): Int? = info.reflekt().firstFieldOrNull {
        name = "field_sourceType"
        superclass()
    }?.get() as? Int

    // 同步回调结束后再读取，覆盖下拉刷新和重新进入朋友圈的常见时间窗口。
    internal fun scheduleSyncReadback(account: String, snsId: Long, commentId: Int? = null) {
        readbackScope.launch {
            var elapsed = 0L
            val readbackTimes = if (commentId == null) listOf(300L, 5_000L, 25_000L) else listOf(5_000L, 25_000L)
            for (millis in readbackTimes) {
                delay(millis - elapsed)
                elapsed = millis
                if (WeApi.selfWxId != account) return@launch

                val info = WeMomentsApi.getSnsInfoBySnsId(snsId)
                val details = if (commentId == null) {
                    markRetainedMoment(account, snsId, info)
                    if (millis < 1_000L) continue
                    val sourceType = WeMomentsApi.getSnsInfoBySnsId(snsId)?.let(::readSourceType)
                    " sourceType=${sourceType ?: "unknown"} sourceBit2=${sourceType?.let { it and 2 != 0 } ?: "unknown"}"
                } else {
                    val present = info?.let { AntiMomentCommentsDelete.hasSyncedComment(it, commentId) }
                    " commentId=$commentId attrBufComment=${present ?: "unknown"}"
                }
                val row = if (info == null) "missing_or_unreadable" else "present"
                WeLogger.i(TAG, "删除通知回读 +${millis / 1_000}s snsId=$snsId row=$row$details")
            }
        }
    }

    override fun allowDelete(table: String, whereClause: String?, whereArgs: Array<String>?): Boolean {
        if (table != TBL_SNS_INFO) return true
        val snsId = singleSnsId(whereClause, whereArgs) ?: return true
        if (snsId == 0L || snsId == Long.MAX_VALUE) return true
        val selfWxId = WeApi.selfWxId
        if (selfWxId.isBlank()) return true
        if (shownTimelineRows.get(selfWxId to snsId) != null) {
            logThrottled("timeline-delete:$snsId", "朋友圈已展示动态进入存储删除 snsId=$snsId")
        }
        val owner = momentAuthors.get(selfWxId to snsId) ?: return true
        if (owner == selfWxId) return true

        if (wasRecentlyOnTimeline(selfWxId, snsId)) recordRetainedTimeline(selfWxId, snsId)
        recordIntercepted(selfWxId, listOf(snsId))
        if (logThrottled("delete:$snsId", "已阻止 SnsInfo 删除 snsId=$snsId") &&
            HostInfo.versionCode == WECHAT_8080_BUILD
        ) {
            scheduleSyncReadback(selfWxId, snsId)
        }
        return false
    }

    internal fun singleSnsId(whereClause: String?, whereArgs: Array<String>?): Long? =
        whereArgs?.singleOrNull()?.takeIf { snsIdSelection.matches(whereClause.orEmpty()) }?.toLongOrNull()

    /** 微信可能重复下发删除通知，每条动态的同类日志最多每分钟一条。 */
    private fun logThrottled(key: String, message: String): Boolean {
        synchronized(deleteLoggedAt) {
            val now = android.os.SystemClock.elapsedRealtime()
            val last = deleteLoggedAt[key]
            if (last != null && now - last < 60_000L) return false
            if (deleteLoggedAt.size >= 200) deleteLoggedAt.clear()
            deleteLoggedAt[key] = now
        }
        WeLogger.i(TAG, message)
        return true
    }

    internal fun hasInterceptMarker(content: ByteArray?): Boolean {
        if (content == null) return false
        return runCatching {
            val description = WeProtoData.fromMessageBytes(content).toJsonObject().opt("5") as? String
            description?.contains(INTERCEPT_MARKER) == true ||
                description == INVISIBLE_MARKER || description?.startsWith("$INVISIBLE_MARKER ") == true
        }.getOrDefault(false)
    }

    private fun markedContent(content: ByteArray, allowMissingDescription: Boolean, marker: String): ByteArray? = runCatching {
        val proto = WeProtoData.fromMessageBytes(content)
        val json = proto.toJsonObject()
        val field = "5"
        if (!json.has(field)) {
            if (!allowMissingDescription) return null
            val description = WeProtoData.fromJsonObject(JSONObject().put(field, marker))
            return content + description.toMessageBytes()
        }
        val text = json.opt(field) as? String ?: return null
        if (text.contains(INTERCEPT_MARKER) || text == marker || text.startsWith("$marker ")) return null
        val original = if (marker == INTERCEPT_MARKER && (text == INVISIBLE_MARKER ||
                text.startsWith("$INVISIBLE_MARKER "))) text.removePrefix(INVISIBLE_MARKER).trim() else text
        val marked = if (original.isEmpty()) marker else "$marker $original "
        if (!proto.setLenUtf8(5, 0, marked)) return null
        proto.toMessageBytes()
    }.onFailure { WeLogger.w(TAG, "动态正文标识处理失败", it) }.getOrNull()
}
