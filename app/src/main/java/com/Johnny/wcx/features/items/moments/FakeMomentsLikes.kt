package com.Johnny.wcx.features.items.moments

import android.content.ContentValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.tencent.mm.plugin.sns.ui.SnsCommentFooter
import com.tencent.mm.protocal.protobuf.SnsObject
import dev.ujhhgtg.reflekt.reflekt
import dev.ujhhgtg.reflekt.utils.createInstance
import com.Johnny.wcx.features.api.core.WeDatabaseApi
import com.Johnny.wcx.features.api.core.WeDatabaseListenerApi
import com.Johnny.wcx.features.api.ui.WeMomentsApi
import com.Johnny.wcx.features.api.ui.WeMomentsContextMenuApi
import com.Johnny.wcx.features.core.Feature
import com.Johnny.wcx.features.core.SwitchFeature
import com.Johnny.wcx.ui.content.AlertDialogContent
import com.Johnny.wcx.ui.content.Button
import com.Johnny.wcx.ui.content.ContactsSelector
import com.Johnny.wcx.ui.content.DefaultColumn
import com.Johnny.wcx.ui.content.TextButton
import com.Johnny.wcx.ui.utils.StarIcon
import com.Johnny.wcx.ui.utils.showComposeDialog
import com.Johnny.wcx.preferences.WePrefs
import com.Johnny.wcx.dexkit.abc.IResolveDex
import com.Johnny.wcx.utils.WeLogger
import com.Johnny.wcx.utils.reflection.ClassLoaders
import org.luckypray.dexkit.DexKitBridge
import org.luckypray.dexkit.query.FindMethod
import org.luckypray.dexkit.query.matchers.MethodMatcher
import com.Johnny.wcx.utils.android.runOnUiThread
import com.Johnny.wcx.utils.android.showToast
import com.Johnny.wcx.utils.android.showToastSuspend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.LinkedList

@Feature(name = "伪集赞", categories = ["朋友圈"], description = "自定义朋友圈点赞用户列表")
object FakeMomentsLikes : SwitchFeature(), WeMomentsContextMenuApi.IMenuItemsProvider,
    WeDatabaseListenerApi.IUpdateListener, IResolveDex {

    private const val TAG = "FakeMomentsLikes"

    /** 配置落盘：进程重启后仍能重注入，否则进朋友圈被服务端重写 attrBuf 就全丢了。 */
    private const val PREF_KEY = "fake_moments_likes"

    // 存储每个朋友圈动态的伪点赞用户配置 (snsId -> Set<WxId>)
    private val fakeLikeWxIds = mutableMapOf<Long, Set<String>>()

    /** 第一次给某条动态设伪点赞时记下它原本的真实点赞人，清除时原样还原。 */
    private val originalLikes = mutableMapOf<Long, List<String>>()
    private lateinit var parseFromMethod: Method
    private lateinit var snsUserProtobufClass: Class<*>
    private lateinit var snsUserProtobufClassWxIdField: Field

    override fun onEnable() {
        snsUserProtobufClass = SnsCommentFooter::class.java.getMethod("getCommentInfo").returnType
        snsUserProtobufClassWxIdField = snsUserProtobufClass.reflekt().firstField { type = String::class }.self
        parseFromMethod = SnsObject::class.reflekt().firstMethod { name = "parseFrom"; superclass() }.self
        loadConfig()
        WeMomentsContextMenuApi.addProvider(this)
        WeDatabaseListenerApi.addListener(this)
    }

    override fun onDisable() {
        WeMomentsContextMenuApi.removeProvider(this)
        WeDatabaseListenerApi.removeListener(this)
    }

    override fun getMenuItems(): List<WeMomentsContextMenuApi.MenuItem> {
        return listOf(
            WeMomentsContextMenuApi.MenuItem(
                777006,
                "伪点赞",
                StarIcon,
                { _, _ -> true }
            ) { moment ->
                val contacts = WeDatabaseApi.getContacts()
                val snsInfo = moment.snsInfo!!
                val snsId = (snsInfo.reflekt().getField("field_snsId", true) as Number).toLong()

                val currentSelected = fakeLikeWxIds[snsId] ?: emptySet()

                showComposeDialog(moment.activity) {
                    var countInput by remember { mutableStateOf("") }

                    AlertDialogContent(
                        title = { Text("伪点赞方式") },
                        text = {
                            DefaultColumn {
                                Button(
                                    onClick = {
                                        onDismiss()
                                        showComposeDialog(moment.activity) {
                                            ContactsSelector(
                                                title = "选择伪点赞用户",
                                                contacts = contacts,
                                                initialSelectedWxIds = currentSelected,
                                                onDismiss = onDismiss,
                                                onConfirm = { selectedWxids ->
                                                    if (selectedWxids.isEmpty()) {
                                                        clearFakeLikes(snsId)
                                                    } else {
                                                        applyFakeLikes(snsId, selectedWxids)
                                                    }
                                                    onDismiss()
                                                }
                                            )
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth()
                                ) { Text("选择指定联系人") }

                                HorizontalDivider()

                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    OutlinedTextField(
                                        value = countInput,
                                        onValueChange = { countInput = it.filter(Char::isDigit) },
                                        label = { Text("随机数量") },
                                        singleLine = true,
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                        modifier = Modifier.weight(1f)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Button(onClick = {
                                        val count = countInput.toIntOrNull() ?: 0
                                        if (count < 0) {
                                            showToast("请输入有效数量!")
                                            return@Button
                                        }
                                        if (count == 0) {
                                            clearFakeLikes(snsId)
                                        } else {
                                            val selected = contacts.shuffled().take(count).map { it.wxId }.toSet()
                                            applyFakeLikes(snsId, selected)
                                        }
                                        onDismiss()
                                    }) { Text("确定") }
                                }
                            }
                        },
                        dismissButton = {
                            TextButton({
                                onDismiss()
                                clearFakeLikes(snsId)
                            }) { Text("清除") }
                        },
                        confirmButton = { TextButton(onDismiss) { Text("取消") } }
                    )
                }
            }
        )
    }

    override fun onUpdate(table: String, values: ContentValues, whereClause: String?, whereArgs: Array<String>?, conflictAlgorithm: Int) {
        try {
            injectFakeLikes(table, values)
        } catch (e: Throwable) {
            WeLogger.e(TAG, "failed to handle database update", e)
        }
    }

    private fun injectFakeLikes(tableName: String, values: ContentValues) = runCatching {
        if (tableName != "SnsInfo") return@runCatching
        // 微信可能把 snsId 塞成 Integer，直接 as? Long 会静默跳过整条注入。
        val snsId = (values.get("snsId") as? Number)?.toLong() ?: return@runCatching
        val fakeWxIds = fakeLikeWxIds[snsId] ?: emptySet()
        if (fakeWxIds.isEmpty()) return@runCatching

        val snsObj = SnsObject()
        parseFromMethod.invoke(snsObj, values.get("attrBuf") as? ByteArray ?: return@runCatching)

        val fakeList = LinkedList<Any>().apply {
            fakeWxIds.forEach { wxid ->
                snsUserProtobufClass.createInstance().apply {
                    snsUserProtobufClassWxIdField.set(this, wxid)
                    add(this)
                }
            }
        }

        snsObj.LikeUserList = fakeList
        snsObj.LikeUserListCount = fakeList.size
        snsObj.LikeCount = fakeList.size
        snsObj.LikeFlag = 1

        values.put("attrBuf", snsObj.toByteArray())
        WeLogger.i(TAG, "成功为朋友圈 $snsId 注入 ${fakeList.size} 个伪点赞")
    }.onFailure { WeLogger.e(TAG, "注入伪点赞失败", it) }

    /**
     * 设置伪点赞：先写内存配置，再立刻把 LikeUserList 写回这条动态的 attrBuf。
     *
     * 之前只写内存，等于「什么都没发生」——只有等微信自己再写一次这条动态（收到新点赞、
     * 服务端刷新）才会被 [injectFakeLikes] 顺手补进去，所以观感就是「设了没反应」。
     * 首次设置时顺便记下原本的真实点赞人，清除时还原，不去掉别人真实的赞。
     */
    private fun applyFakeLikes(snsId: Long, wxIds: Set<String>) {
        if (wxIds.isEmpty()) {
            clearFakeLikes(snsId)
            return
        }
        CoroutineScope(Dispatchers.IO).launch {
            var origin: List<String>? = null
            val applied = WeMomentsApi.rewriteSnsInfoAttrBuf(snsId) { raw ->
                origin = if (originalLikes.containsKey(snsId)) originalLikes[snsId] else wxIdsOf(raw)
                rewriteLikes(raw, wxIds.toList())
            }
            if (!applied) {
                WeLogger.w(TAG, "伪点赞写回失败：snsId=$snsId")
                showToastSuspend("伪点赞写入失败，请查看日志")
                return@launch
            }
            fakeLikeWxIds[snsId] = wxIds
            originalLikes[snsId] = origin ?: emptyList()
            saveConfig()
            runOnUiThread { refreshMomentsLists() }
            WeLogger.i(TAG, "已写回 ${wxIds.size} 个伪点赞：snsId=$snsId")
            showToastSuspend("已设置 ${wxIds.size} 个伪点赞")
        }
    }

    /** 清除伪点赞：把 LikeUserList 还原成首次设置时记下的真实点赞人。 */
    private fun clearFakeLikes(snsId: Long) {
        // 没有本机快照就说明这条动态从没被我们改过，别去写库，否则会把真实点赞抹掉。
        val restore = originalLikes[snsId]
        if (restore == null) {
            fakeLikeWxIds.remove(snsId)
            showToast("这条动态没有伪点赞配置")
            return
        }
        CoroutineScope(Dispatchers.IO).launch {
            val applied = WeMomentsApi.rewriteSnsInfoAttrBuf(snsId) { raw -> rewriteLikes(raw, restore) }
            if (!applied) {
                WeLogger.w(TAG, "伪点赞清除失败：snsId=$snsId")
                showToastSuspend("伪点赞清除失败，请查看日志")
                return@launch
            }
            fakeLikeWxIds.remove(snsId)
            originalLikes.remove(snsId)
            saveConfig()
            runOnUiThread { refreshMomentsLists() }
            showToastSuspend(
                if (restore.isEmpty()) "已清除伪点赞" else "已还原 ${restore.size} 个真实点赞"
            )
        }
    }

    /** 读出 attrBuf 里现有的点赞人（只取用户名，昵称是即时查的）。 */
    private fun wxIdsOf(raw: ByteArray): List<String> = runCatching {
        val obj = SnsObject()
        parseFromMethod.invoke(obj, raw)
        // LikeUserList 在 stub 上是平台类型，按 List<*> 取再过滤，避免多一层泛型推断。
        val entries = (obj.LikeUserList as? List<*>) ?: emptyList<Any>()
        entries.mapNotNull { entry ->
            entry ?: return@mapNotNull null
            runCatching { snsUserProtobufClassWxIdField.get(entry) as? String }.getOrNull()
        }
    }.getOrDefault(emptyList())

    /** 把 LikeUserList 整体替换成给定名单，并同步三个计数/标志字段。 */
    private fun rewriteLikes(raw: ByteArray, wxIds: List<String>): ByteArray? = runCatching {
        val obj = SnsObject()
        parseFromMethod.invoke(obj, raw)
        val list = LinkedList<Any>().apply {
            wxIds.forEach { wxid ->
                snsUserProtobufClass.createInstance().apply {
                    snsUserProtobufClassWxIdField.set(this, wxid)
                    add(this)
                }
            }
        }
        obj.LikeUserList = list
        obj.LikeUserListCount = list.size
        obj.LikeCount = list.size
        obj.LikeFlag = if (list.isEmpty()) 0 else 1
        obj.toByteArray()
    }.getOrNull()

    /**
     * 读回上次落盘的伪点赞配置。
     *
     * 伪评论一直带持久化，所以进程重启、朋友圈被服务端重写之后还能靠 `onUpdate` 重注入；
     * 伪点赞以前只有内存 map，重启即空，于是「退出再进就没了」。这里补上同一套。
     */
    private fun loadConfig() {
        fakeLikeWxIds.clear()
        originalLikes.clear()
        val raw = runCatching { WePrefs.getString(PREF_KEY) }.getOrNull() ?: return
        runCatching {
            val root = JSONObject(raw)
            root.keys().forEach { key ->
                val snsId = key.toLongOrNull() ?: return@forEach
                val entry = root.optJSONObject(key) ?: return@forEach
                val likes = entry.optJSONArray("wxIds").toStringList()
                val origin = entry.optJSONArray("origin").toStringList()
                if (likes.isEmpty()) return@forEach
                fakeLikeWxIds[snsId] = likes.toSet()
                originalLikes[snsId] = origin
            }
            WeLogger.i(TAG, "已载入 " + fakeLikeWxIds.size + " 条伪点赞配置")
        }.onFailure { WeLogger.e(TAG, "读取伪点赞配置失败", it) }
    }

    private fun saveConfig() {
        runCatching {
            val root = JSONObject()
            fakeLikeWxIds.forEach { (snsId, wxIds) ->
                val entry = JSONObject()
                entry.put("wxIds", JSONArray(wxIds.toList()))
                entry.put("origin", JSONArray(originalLikes[snsId].orEmpty()))
                root.put(snsId.toString(), entry)
            }
            WePrefs.putString(PREF_KEY, root.toString())
        }.onFailure { WeLogger.e(TAG, "保存伪点赞配置失败", it) }
    }

    private fun JSONArray?.toStringList(): List<String> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { i ->
            optString(i).takeIf { it.isNotBlank() }
        }

    /**
     * 让已经打开的朋友圈信息流重新绑定一遍，刚写进 attrBuf 的伪点赞/伪评论能立刻看到。
     * 纯反射遍历当前 Activity 记录，不依赖额外 API；由「伪评论」写库后调用。
     */
    internal fun refreshMomentsLists() {
        // 解析要跑 dex 全量搜索，不能放在 UI 线程；先起后台，等用户真正改配置时通常已经就绪。
        ensureImproveRefreshMethodAsync()
        runCatching {
            val atClass = Class.forName("android.app.ActivityThread")
            val thread = atClass.getDeclaredMethod("currentActivityThread").invoke(null)
            val records = atClass.getDeclaredField("mActivities")
                .apply { isAccessible = true }
                .get(thread) as? Map<*, *> ?: return
            records.values.forEach { record ->
                val activity = record?.javaClass?.getDeclaredField("activity")
                    ?.apply { isAccessible = true }
                    ?.get(record) as? android.app.Activity ?: return@forEach
                // 朋友圈页的类名在 8.0.80 上既有 SnsTimeLineUI 也有 ImproveSnsTimelineUI，
                // 用「包含 sns」比前缀更稳。
                if (!activity.javaClass.name.contains("sns", ignoreCase = true)) return@forEach
                activity.runOnUiThread {
                    val decor = activity.window?.decorView ?: return@runOnUiThread
                    // 现在的朋友圈主界面是 ImproveSnsTimelineUI，数据挂在一个 MvvmList 上，
                    // 不是 ListView + BaseAdapter，下面那套 invalidate/notify 对它完全无效
                    // （上一版日志 reload=0 就是这个原因）。
                    val improved = refreshImproveTimeline(activity)
                    val before = reloadCount
                    val adapters = refreshListsIn(decor)
                    val reloaded = reloadCount - before
                    decor.requestLayout()
                    decor.invalidate()
                    // 这一条是定位用的：设置完若仍不刷新，看日志里 adapters 是不是 0，
                    // 0 说明没遍历到时间线的适配器，非 0 说明绑定了但数据源没变。
                    WeLogger.i(
                        TAG,
                        "刷新朋友圈视图: " + activity.javaClass.simpleName +
                            " improve=" + improved + " adapters=" + adapters + " reload=" + reloaded
                    )
                }
            }
        }.onFailure { WeLogger.w(TAG, "刷新朋友圈列表失败", it) }
    }

    /** 递归找适配器并重绑，返回本次触发重绑的适配器个数。 */
    private fun refreshListsIn(view: android.view.View?): Int {
        if (view !is android.view.ViewGroup) return 0
        var count = 0
        runCatching {
            val adapter = view.javaClass.getMethod("getAdapter").invoke(view)
            if (adapter != null) {
                // 光 notifyDataSetChanged 只是拿「内存里那批旧对象」重新绑定视图，数据源还是撤回前的
                // attrBuf，所以界面上什么都没变（日志里 adapters=3 却看不到伪点赞就是这个原因）。
                // 朋友圈时间线适配器（BaseAdapter 子类）自带一个 `(String) -> void` 的本地重载方法，
                // 调一次会重新从 SnsMicroMsg.db 拉数据、重建对象，这才是「下拉刷新」等效的效果。
                val reloaded = reloadTimelineAdapter(adapter)
                adapter.javaClass.getMethod("notifyDataSetChanged").invoke(adapter)
                count++
                if (reloaded) reloadCount++
            }
        }
        runCatching { view.javaClass.getMethod("invalidateViews").invoke(view) }
        runCatching { view.invalidate() }
        for (i in 0 until view.childCount) count += refreshListsIn(view.getChildAt(i))
        return count
    }

    /** Improve 时间线本地重载入口（MvvmList 里引用了 submitRefreshAll 的那一个）。 */
    @Volatile
    private var improveRefreshMethod: java.lang.reflect.Method? = null

    /** submitRefreshAll 的所有候选：日志里出现过 ConcurrentMvvmList#f 和另一个，
     *  取哪一个要看参数类型跟手上的实例对不对得上，不能盲取第一个。 */
    @Volatile
    private var improveRefreshCandidates: List<java.lang.reflect.Method> = emptyList()

    override fun resolveDex(dexKit: DexKitBridge) {
        runCatching {
            val candidates = dexKit.findMethod(
                FindMethod().apply { matcher(MethodMatcher().usingStrings("submitRefreshAll")) }
            ).mapNotNull { runCatching { it.getMethodInstance(ClassLoaders.HOST) }.getOrNull() }
                .filter { it.returnType == Void.TYPE && it.declaringClass.name.startsWith("com.tencent.mm.plugin.mvvmlist") }
                .distinctBy { it.toGenericString() }
            improveRefreshCandidates = preferBaseCandidates(candidates)
            improveRefreshMethod = improveRefreshCandidates.firstOrNull()
            WeLogger.i(TAG, "Improve 时间线重载入口 candidates=" + describe(candidates) + " picked=" + (improveRefreshMethod?.let { it.declaringClass.name + "#" + it.name } ?: "null"))
        }.onFailure { WeLogger.w(TAG, "Improve 时间线重载入口定位失败", it) }
    }

    /** 运行期补解析：这个 Feature 没有 dex 委托，缓存校验会判成「命中」而跳过 resolveDex，
     *  重启后 improveRefreshMethod 又是 null —— 所以必须自己按需再解析一次。 */
    @Volatile
    private var improveMethodResolving = false

    private fun ensureImproveRefreshMethodAsync() {
        if (improveRefreshMethod != null || improveMethodResolving) return
        improveMethodResolving = true
        Thread {
            runCatching {
                com.Johnny.wcx.utils.reflection.withDexKit { dexKit ->
                    val candidates = dexKit.findMethod(
                        FindMethod().apply { matcher(MethodMatcher().usingStrings("submitRefreshAll")) }
                    ).mapNotNull { runCatching { it.getMethodInstance(ClassLoaders.HOST) }.getOrNull() }
                        .filter { it.returnType == Void.TYPE && it.declaringClass.name.startsWith("com.tencent.mm.plugin.mvvmlist") }
                        .distinctBy { it.toGenericString() }
                    improveRefreshCandidates = preferBaseCandidates(candidates)
                    improveRefreshMethod = improveRefreshCandidates.firstOrNull()
                    WeLogger.i(TAG, "Improve 时间线重载入口(运行期) candidates=" + describe(candidates) + " picked=" + (improveRefreshMethod?.let { it.declaringClass.name + "#" + it.name } ?: "null"))
                }
            }.onFailure { WeLogger.w(TAG, "Improve 时间线重载入口（运行期）定位失败", it) }
            improveMethodResolving = false
        }.apply { isDaemon = true }.start()
    }

    /** 优先「声明在 MvvmList 本体上」的候选：日志里 ConcurrentMvvmList#f 要求第一个参数是 ConcurrentMvvmList，
     *  而我们手上的实例是 MvvmList，传进去直接 NPE（上一版就是 improve 调用了但失败）。 */
    private fun preferBaseCandidates(list: List<java.lang.reflect.Method>): List<java.lang.reflect.Method> =
        list.sortedBy { m ->
            when {
                m.declaringClass.name == "com.tencent.mm.plugin.mvvmlist.MvvmList" -> 0
                else -> 1
            }
        }

    private fun describe(list: List<java.lang.reflect.Method>): String =
        list.joinToString(";") { m -> m.declaringClass.name + "#" + m.name + "(" + m.parameterTypes.joinToString(",") { it.simpleName } + ")" }

    private fun refreshImproveTimeline(activity: android.app.Activity): Boolean {
        if (improveRefreshCandidates.isEmpty() || improveRefreshMethod == null) {
            ensureImproveRefreshMethodAsync()
            WeLogger.w(TAG, "Improve 刷新跳过：submitRefreshAll 入口还没有解析好，已在后台补解析")
            return false
        }
        val mvvmClass = runCatching { Class.forName("com.tencent.mm.plugin.mvvmlist.MvvmList") }.getOrNull() ?: run {
            WeLogger.w(TAG, "Improve 刷新跳过：找不到 MvvmList 类")
            return false
        }
        // MvvmList 不一定挂在 View 树里：可能在 Activity 字段、RecyclerView 的 adapter 里、甚至 ViewHolder 上。
        // 上一版只从 decorView 往下找一层，结果 improve=false（null），所以这里换成多入口 + 更深搜索。
        val roots = ArrayList<Any>()
        roots += activity
        activity.window?.decorView?.let { roots += it }
        runCatching { collectAdapters(activity.window?.decorView, roots) }
        var mvvmList = roots.asSequence()
            .mapNotNull { root -> findNestedInstance(root, mvvmClass) }
            .firstOrNull()
        if (mvvmList == null) {
            WeLogger.w(TAG, "Improve 刷新失败：roots=" + roots.size + " 里没找到 MvvmList 实例（activity=" + activity.javaClass.name + "）")
            return false
        }
        // 如果候选的参数类型跟找到的实例对不上（例如候选要 ConcurrentMvvmList，手上是 MvvmList），
        // 就按候选的参数类型再搜一次实例，别直接放弃。
        if (improveRefreshCandidates.none { m -> m.parameterCount == 0 || m.parameterTypes[0].isInstance(mvvmList) }) {
            for (candidate in improveRefreshCandidates) {
                if (candidate.parameterCount == 0) continue
                val expected = candidate.parameterTypes[0]
                val found = roots.asSequence()
                    .mapNotNull { root -> findNestedInstance(root, expected) }
                    .firstOrNull()
                if (found != null) {
                    mvvmList = found
                    WeLogger.i(TAG, "Improve 刷新：按候选参数类型重新找到实例=" + found.javaClass.name)
                    break
                }
            }
        }
        // 关键：候选里挑「第一个参数能吃下手上这个实例」的那一个。
        // ConcurrentMvvmList#f 的第 0 参是 ConcurrentMvvmList，传 MvvmList 实例会直接 NPE。
        val method = improveRefreshCandidates.firstOrNull { m ->
            m.parameterCount == 0 || (m.parameterTypes[0].isInstance(mvvmList))
        } ?: run {
            WeLogger.w(
                TAG,
                "Improve 刷新跳过：候选与实例不匹配 instance=" + mvvmList.javaClass.name +
                    " candidates=" + describe(improveRefreshCandidates)
            )
            return false
        }
        WeLogger.i(
            TAG,
            "Improve 刷新：找到 MvvmList=" + mvvmList.javaClass.name +
                " method=" + method.declaringClass.name + "#" + method.name +
                " static=" + java.lang.reflect.Modifier.isStatic(method.modifiers) +
                " params=" + method.parameterTypes.joinToString(",") { it.simpleName }
        )
        return runCatching {
            method.isAccessible = true
            val isStatic = java.lang.reflect.Modifier.isStatic(method.modifiers)
            // 参数按类型兜底填充：MvvmList 给实例、int/long 给 1、boolean 给 false、其余 null。
            // 之前只按「第 0 个参数」猜，参数个数一变就整条调用失败，而且失败被 getOrDefault 吞掉了。
            val args = method.parameterTypes.map { t ->
                when {
                    t == mvvmClass || mvvmClass.isAssignableFrom(t) -> mvvmList
                    t == Integer.TYPE || t == java.lang.Long.TYPE -> 1
                    t == java.lang.Boolean.TYPE -> false
                    else -> null
                }
            }.toTypedArray()
            if (isStatic) method.invoke(null, *args) else method.invoke(mvvmList, *args)
            true
        }.getOrElse { error ->
            WeLogger.w(TAG, "Improve 刷新调用失败：method=" + method.name + " " + error.message, error)
            false
        }
    }

    /** 收集 View 树里所有 RecyclerView/AbsListView 的 adapter，作为 MvvmList 的搜索入口。 */
    private fun collectAdapters(view: android.view.View?, out: MutableList<Any>) {
        if (view == null) return
        runCatching {
            val adapter = view.javaClass.getMethod("getAdapter").invoke(view)
            if (adapter != null) out += adapter
        }
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) collectAdapters(view.getChildAt(i), out)
        }
    }

    /** 在对象图里按字段深度找指定类型的实例（MvvmList 挂在 Activity / adapter / view holder 里）。 */
    private fun findNestedInstance(root: Any?, expected: Class<*>): Any? {
        root ?: return null
        val visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Any, Boolean>())
        fun visit(value: Any?, depth: Int): Any? {
            value ?: return null
            if (expected.isInstance(value)) return value
            if (depth >= 8 || !visited.add(value)) return null
            val name = value.javaClass.name
            if (!name.startsWith("com.tencent.mm.") && !name.startsWith("androidx.") &&
                !name.startsWith("android.widget.") && !name.startsWith("android.view.") &&
                !name.startsWith("java.util.")
            ) return null
            var type: Class<*>? = value.javaClass
            while (type != null && type != Any::class.java) {
                for (field in type.declaredFields) {
                    if (java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
                    runCatching { field.isAccessible = true }
                    val nested = runCatching { field.get(value) }.getOrNull() ?: continue
                    if (expected.isInstance(nested)) return nested
                    visit(nested, depth + 1)?.let { return it }
                }
                type = type.superclass
            }
            return null
        }
        return visit(root, 0)
    }

    @Volatile
    private var reloadCount = 0

    /**
     * 让时间线适配器按本地库重建数据。按结构找入口：BaseAdapter 子类上 `(String) -> void`
     * 的非静态方法（上游定位锚点是 "onNotifyChange" / "SnsTimeLineVendingAdapter"，
     * 混淆后类名不可靠，签名是稳定的）。
     */
    private fun reloadTimelineAdapter(adapter: Any): Boolean {
        if (adapter !is android.widget.BaseAdapter) return false
        return runCatching {
            val method = adapter.javaClass.methods.firstOrNull { m ->
                !java.lang.reflect.Modifier.isStatic(m.modifiers) &&
                    m.returnType == Void.TYPE &&
                    m.parameterTypes.size == 1 &&
                    m.parameterTypes[0] == String::class.java
            } ?: return false
            method.isAccessible = true
            method.invoke(adapter, "")
            true
        }.getOrDefault(false)
    }
}
