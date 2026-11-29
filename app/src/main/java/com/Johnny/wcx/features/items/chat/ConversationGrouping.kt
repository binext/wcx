package com.Johnny.wcx.features.items.chat

import android.content.Context
import android.view.View
import android.widget.ListView
import androidx.activity.ComponentActivity
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.StartOffset
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.composables.icons.materialsymbols.MaterialSymbols
import com.composables.icons.materialsymbols.outlined.Add
import com.composables.icons.materialsymbols.outlined.Check
import com.composables.icons.materialsymbols.outlined.Delete
import com.composables.icons.materialsymbols.outlined.Edit
import com.composables.icons.materialsymbols.outlined.Settings
import com.composables.icons.materialsymbols.outlined.Swap_vert
import com.Johnny.wcx.dexkit.abc.IResolveDex
import com.Johnny.wcx.dexkit.dsl.dexMethod
import com.Johnny.wcx.features.api.core.WeConversationApi
import com.Johnny.wcx.features.api.core.WeDatabaseApi
import com.Johnny.wcx.features.api.core.models.IWeContact
import com.Johnny.wcx.features.core.ClickableFeature
import com.Johnny.wcx.features.core.Feature
import com.Johnny.wcx.features.items.contacts.HideContacts
import com.Johnny.wcx.preferences.WePrefs.Companion.prefOption
import com.Johnny.wcx.ui.content.AlertDialogContent
import com.Johnny.wcx.ui.content.Button
import com.Johnny.wcx.ui.content.ContactsSelector
import com.Johnny.wcx.ui.content.DefaultColumn
import com.Johnny.wcx.ui.content.IconButton
import com.Johnny.wcx.ui.content.TextButton
import com.Johnny.wcx.ui.utils.InjectedUiTheme
import com.Johnny.wcx.ui.utils.LifecycleOwnerProvider
import com.Johnny.wcx.ui.utils.setLifecycleOwner
import com.Johnny.wcx.ui.utils.showComposeDialog
import com.Johnny.wcx.utils.DiagLog
import com.Johnny.wcx.utils.WeLogger
import com.Johnny.wcx.utils.android.showToast
import com.Johnny.wcx.utils.android.runOnUiThread
import com.Johnny.wcx.utils.fs.KnownPaths
import com.Johnny.wcx.utils.serialization.DefaultJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.div
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import java.lang.reflect.Modifier as JavaModifier

@Feature(name = "对话分组", categories = ["聊天"], description = "向主页顶部添加 Tab 栏, 将对话分组\n建议同时启用「界面美化/隐藏主页下滑「最近」页」")
object ConversationGrouping : ClickableFeature(), IResolveDex {

    const val GROUP_PREFIX = "wcxlc_group_"

    /**
     * 分组 id 的历史前缀（旧品牌时期写入 `conversation_groups.json` 的值）。
     * [loadGroups] 读到旧前缀时会就地改写为新前缀并回写，避免用户已存的分组
     * 被 `isGroupId` 过滤器滤掉（表现为升级后分组全部消失）。
     * 固定的「全部」tab id（`wekit_group_all`）同样以该前缀开头，一并被升级。
     */
    private const val LEGACY_GROUP_PREFIX = "wekit_group_"

    // The fixed "全部" tab. It behaves like a group for ordering purposes — it can be dragged to any
    // position and that position is persisted alongside the real groups — but it can never be
    // edited or deleted, and selecting it applies no filter (null predicate). It's stored as an
    // ordinary ChatGroup entry (identified solely by this id) so the list order is enough to
    // remember where it sits.
    private const val ALL_TAB_ID = "${GROUP_PREFIX}all"

    private fun isAllTab(id: String?): Boolean = id == ALL_TAB_ID

    private fun allTab(): ChatGroup = ChatGroup(id = ALL_TAB_ID, name = "全部")

    // The SQL predicate for the currently selected tab, injected into WeChat's homepage
    // conversation-list query. null = "全部" (no filtering). We resolve the predicate once, when the
    // tab is tapped (on the main thread), so the query hook itself never runs nested DB reads while
    // WeChat is mid-query. Switching tabs then just asks WeChat to reload the cursor.
    @Volatile
    private var activePredicate: String? = null

    // 当前选中的分组 id（ALL_TAB_ID / null = 全部）。分组栏所在的 ComposeView 会在 MainUI
    // 重建时被整块丢掉，局部 state 随之清零；只把谓词存在 activePredicate 里就会出现
    // 「列表不过滤、tab 却还停在某个分组」的错位（表现为返回首页后分组里冒出公众号盒子、
    // 切一下 tab 又正常）。所以把选中态提到对象字段，重装分组栏时据此恢复。
    @Volatile
    private var activeGroupId: String? = null

    // 手动 / SQL 分组（username 白名单）是否要把被折叠的成员行投影回根级。预设分组不展开：
    // 「自动所有公众号」一旦展开，上千个公众号会全部摊进列表。
    @Volatile
    private var expandFoldedMembers = false

    /**
     * 「分组内展开归拢会话」：手动 / SQL 分组是否把「挂在归拢文件夹下」的会话当成根级行，
     * 让它在分组里直接出现（而不是只出现在文件夹里）。默认开，可在「对话分组」设置里关。
     * 关掉后只影响 wekit_folder_% 这一种容器，订阅号/服务号等四容器的抬平不受影响。
     */
    private var expandAggregationFolders by prefOption("conversation_grouping_expand_folders", true)

    private val groupsFile by lazy { KnownPaths.moduleData / "conversation_groups.json" }

    @Volatile
    private var groupsCache: List<ChatGroup>? = null

    private val groupMembersCache = ConcurrentHashMap<String, List<String>>()

    private var headerComposeView: ComposeView? = null
    private var headerListHost: Any? = null

    override fun onEnable() {
        hookConversationListQuery()

        methodOnTabCreate.hookAfter {
            thisObject?.let(::installGroupHeader)
        }
        // 返回首页时也尝试安装，覆盖主页已创建后才启用功能的情况。宿主未声明 onResume 时
        // 仅记录日志跳过：不向父类扩大 Hook 范围，也不影响其余功能启用。
        val hostClass = methodOnTabCreate.method.declaringClass
        val onResume = runCatching { hostClass.getDeclaredMethod("onResume") }.getOrNull()
        if (onResume == null) {
            WeLogger.w(TAG, "宿主类未声明 onResume，跳过返回首页重装分组栏: ${hostClass.name}")
        } else {
            runCatching {
                onResume.hookAfter { thisObject?.let(::installGroupHeader) }
            }.onFailure { WeLogger.w(TAG, "注册 onResume 分组栏重装 Hook 失败", it) }
        }
    }

    private fun findConversationListHost(mainUi: Any): Any? {
        for (type in generateSequence<Class<*>>(mainUi.javaClass) { it.superclass }) {
            for (field in type.declaredFields) {
                if (JavaModifier.isStatic(field.modifiers)) continue
                val hostType = field.type
                // 8.0.79 将列表移到统一控制器中，ListView/RecyclerView 共用头部接口。
                val hasHeaderApi = hostType.methods.any {
                    it.name == "addHeaderView" && it.parameterTypes.contentEquals(arrayOf(View::class.java))
                } && hostType.methods.any {
                    it.name == "removeHeaderView" && it.parameterTypes.contentEquals(arrayOf(View::class.java))
                }
                if (!ListView::class.java.isAssignableFrom(hostType) && !hasHeaderApi) continue
                val host = runCatching { field.isAccessible = true; field.get(mainUi) }.getOrNull()
                if (host != null) return host
            }
        }
        return null
    }

    private fun removeGroupHeader() {
        val view = headerComposeView ?: return
        val host = headerListHost ?: return
        // 宿主接口可能不存在；即使移除失败也要丢弃引用，否则后续无法重建分组栏。
        invokeHeaderMethod(host, "removeHeaderView", view)
        view.disposeComposition()
        headerComposeView = null
        headerListHost = null
    }

    /**
     * 宿主既可能是 ListView，也可能是 8.0.79 的统一会话列表控制器，头部接口一律反射调用。
     * 任一环节缺失都不应中断功能启用，因此只记录日志并返回是否调用成功。
     */
    private fun invokeHeaderMethod(host: Any, name: String, view: View): Boolean = runCatching {
        host.javaClass.getMethod(name, View::class.java).invoke(host, view)
        true
    }.getOrElse {
        WeLogger.w(TAG, "调用会话列表 $name 失败: ${host.javaClass.name}", it)
        false
    }

    /** 宿主可能是 View，也可能是不继承 View 的控制器；后者按 getContext() 取值。 */
    private fun resolveHostContext(host: Any): Context? {
        if (host is View) return host.context
        return runCatching { host.javaClass.getMethod("getContext").invoke(host) as? Context }
            .getOrNull()
    }

    /**
     * 让「选中态」与「过滤谓词」始终保持一致。
     *
     * 典型坏路径：从会话页返回首页时 MainUI 重建 → 分组栏的 ComposeView 被丢弃 → 局部
     * selectedGroupId 清零、predicate 清空，而列表紧接着 reload 一次全量查询，于是分组 Tab
     * 视觉上还在、内容却是全量（公众号盒子等行就"跑进"分组里），直到用户切一次 Tab 才恢复。
     */
    private fun reapplyActiveFilterIfLost() {
        val groupId = activeGroupId?.takeUnless { isAllTab(it) } ?: return
        val group = loadGroups().firstOrNull { it.id == groupId }
        if (group == null) {
            DiagLog.once("grp.reapply", 500L, "gone:$groupId") {
                "active group no longer exists, fall back to ALL: $groupId"
            }
            // 分组已被删除：回落「全部」，避免留下一条永远匹配不到任何行的谓词。
            activeGroupId = null
            activePredicate = null
            WeConversationApi.reloadConversations()
            return
        }
        if (activePredicate != null) {
            DiagLog.once("grp.reapply", 500L, "alive:$groupId") {
                "predicate still alive, nothing to restore: $groupId"
            }
            return
        }
        DiagLog.once("grp.reapply", 500L, "restore:$groupId") {
            "predicate LOST while group=$groupId still selected -> restore + reload"
        }
        setActiveGroup(group)
        WeConversationApi.reloadConversations()
    }

    private fun installGroupHeader(mainUi: Any) {
        val host = findConversationListHost(mainUi) ?: run {
            WeLogger.w(TAG, "未找到会话列表头部接口: ${mainUi.javaClass.name}")
            return
        }
        // 诊断：每次 onResume/主页重建进来时的关键状态（判断"返回首页有没有把谓词弄丢"）
        DiagLog.once("grp.install", 500L, "host=${System.identityHashCode(host)}") {
            "enter: group=${activeGroupId ?: "-"} predicate=${activePredicate != null} " +
                "headerView=${headerComposeView != null} sameHost=${headerListHost === host}"
        }
        // 选中态还在、谓词却被清空了（重建/异常路径），先把过滤补回去再决定是否重装分组栏，
        // 避免列表在「tab 仍停在分组」的状态下跑一次全量查询。
        reapplyActiveFilterIfLost()
        if (headerListHost === host && headerComposeView != null) {
            DiagLog.once("grp.install", 500L, "keep:${activeGroupId ?: "-"}") { "header alive, keep as is" }
            return
        }
        val context = resolveHostContext(host) ?: run {
            WeLogger.w(TAG, "无法从会话列表宿主获取 Context: ${host.javaClass.name}")
            return
        }
        removeGroupHeader()
        val hadPredicate = activePredicate != null
        activePredicate = null
        // 诊断：这里到 setActiveGroup 之间是「谓词空窗」，如果这期间有列表查询就会渲染全量（闪屏来源之一）
        DiagLog.once("grp.window", 500L, "open:${activeGroupId ?: "-"}") {
            "predicate null window OPEN (hadPredicate=$hadPredicate group=${activeGroupId ?: "-"})"
        }
        // 分组栏要重建：恢复上次选中的分组（若已被删除则回落到「全部」），
        // 让 tab 选中态和列表过滤始终一致。
        val restoreGroup = activeGroupId
            ?.takeUnless { isAllTab(it) }
            ?.let { id -> loadGroups().firstOrNull { it.id == id } }
        if (restoreGroup == null) activeGroupId = null
        val composeView = ComposeView(context).apply {
                val lifecycleOwner = LifecycleOwnerProvider.lifecycleOwner
                setLifecycleOwner(lifecycleOwner)

                // These values get lost when ComposeView becomes invisible, so we have to lift them
                // out of the Composable.
                val selectedGroupIdState = mutableStateOf(restoreGroup?.id ?: ALL_TAB_ID)
                val groupsState = mutableStateOf(loadGroups())
                setContent {
                    InjectedUiTheme {
                        var selectedGroupId by selectedGroupIdState
                        var groups by groupsState

                        ConversationTabs(
                            groups = groups,
                            selectedGroupId = selectedGroupId,
                            onTabSelected = { groupId ->
                                selectedGroupId = groupId
                                selectTab(groups.find { it.id == groupId })
                            },
                            onCreateGroup = {
                                showCreateGroupDialog(context) {
                                    groups = loadGroups()
                                }
                            },
                            onEditGroup = { group ->
                                showEditGroupDialog(
                                    context = context,
                                    group = group,
                                    onGroupUpdated = {
                                        groups = loadGroups()
                                        // Recompute the filter if the edited group is the active one.
                                        if (selectedGroupId == group.id) selectTab(groups.find { it.id == group.id })
                                    },
                                    onGroupDeleted = {
                                        groups = loadGroups()
                                        if (selectedGroupId == group.id) {
                                            selectedGroupId = ALL_TAB_ID
                                            selectTab(null)
                                        }
                                    }
                                )
                            },
                            onDeleteGroup = { group ->
                                saveGroups(loadGroups().filterNot { it.id == group.id })
                                groups = loadGroups()
                                if (selectedGroupId == group.id) {
                                    selectedGroupId = ALL_TAB_ID
                                    selectTab(null)
                                }
                                // Force a UI refresh so the tab bar re-renders without the deleted group.
                                WeConversationApi.reloadConversations()
                                showToast("已删除「${group.name}」")
                            },
                            onReorder = { orderedIds ->
                                val current = loadGroups()
                                val byId = current.associateBy { it.id }
                                val reordered = orderedIds.mapNotNull { byId[it] }
                                // Keep any groups that somehow weren't in the ordered list appended.
                                val missing = current.filterNot { g -> orderedIds.contains(g.id) }
                                saveGroups(reordered + missing)
                                groups = loadGroups()
                            }
                        )
                    }
                }
            }
        if (!invokeHeaderMethod(host, "addHeaderView", composeView)) {
            // 挂载失败时释放刚创建的 ComposeView，避免它永久脱离视图树。
            composeView.disposeComposition()
            return
        }
        headerComposeView = composeView
        headerListHost = host
        // 重建后把过滤条件补回去：否则这一轮 reload 会拿 null 谓词跑，列表短暂（在下次切 tab
        // 之前一直）显示全量，分组里就会冒出本该被过滤掉的公众号盒子等行。
        if (restoreGroup != null) {
            setActiveGroup(restoreGroup)
        }
        DiagLog.once("grp.window", 500L, "close:${activeGroupId ?: "-"}") {
            "predicate null window CLOSED (predicate=${activePredicate != null} reload=${hadPredicate || restoreGroup != null})"
        }
        if (hadPredicate || restoreGroup != null) WeConversationApi.reloadConversations()
        WeLogger.i(TAG, "分组栏已插入: ${host.javaClass.name}")
    }

    override fun onDisable() {
        // Clear the active predicate so the conversation list shows all conversations.
        activePredicate = null
        activeGroupId = null
        expandFoldedMembers = false
        // Remove the tab bar header view from the ListView to clean up the UI.
        // Must run on the UI thread since it manipulates the View hierarchy.
        runOnUiThread {
            removeGroupHeader()
        }
        // Invalidate the cache so loadGroups re-reads from disk next time.
        groupsCache = null
        groupMembersCache.clear()
        // Reload the conversation list to reflect the removed filter.
        WeConversationApi.reloadConversations()
    }

    // =========================================================================
    // 设置页面 — 总开关 + 新增分组 + 分组列表(⚙)
    // =========================================================================
    override fun onClick(context: ComponentActivity) {
        showComposeDialog(context) {
            var masterEnabled by remember { mutableStateOf(isEnabled) }
            var groups by remember { mutableStateOf(loadGroups().filter { !isAllTab(it.id) }) }

            AlertDialogContent(
                title = { Text("对话分组") },
                text = {
                    Column(
                        modifier = Modifier.verticalScroll(rememberScrollState())
                    ) {
                        // 总开关
                        ListItem(
                            modifier = Modifier.clickable { masterEnabled = !masterEnabled },
                            trailingContent = {
                                Switch(checked = masterEnabled, onCheckedChange = null)
                            },
                            headlineContent = { Text("总开关", fontWeight = FontWeight.SemiBold) },
                            supportingContent = {
                                Text("向主页顶部添加 Tab 栏，将对话分组\n建议同时启用「界面美化/隐藏主页下滑「最近」页」")
                            }
                        )

                        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

                        // 分组内展开归拢会话
                        var expandFolders by remember { mutableStateOf(expandAggregationFolders) }
                        ListItem(
                            modifier = Modifier.clickable {
                                expandFolders = !expandFolders
                                expandAggregationFolders = expandFolders
                                // 谓词不变，只是展开策略变了：直接让列表重跑一次查询即可生效
                                WeConversationApi.reloadConversations()
                            },
                            trailingContent = {
                                Switch(checked = expandFolders, onCheckedChange = null)
                            },
                            headlineContent = { Text("分组内展开归拢会话") },
                            supportingContent = {
                                Text("手动 / SQL 分组里，把挂在归拢文件夹下的会话直接显示在分组内（不必进文件夹）\n关掉后这些会话只在文件夹里出现")
                            }
                        )

                        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

                        // 新增自定义分组
                        Button(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp),
                            onClick = {
                                showCreateGroupDialog(context) {
                                    groups = loadGroups().filter { !isAllTab(it.id) }
                                }
                            }
                        ) {
                            Icon(
                                imageVector = MaterialSymbols.Outlined.Add,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text("新增自定义分组")
                        }

                        Spacer(Modifier.height(8.dp))

                        // 已创建分组列表
                        if (groups.isEmpty()) {
                            Text(
                                "暂无自定义分组",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(16.dp)
                            )
                        } else {
                            groups.forEach { group ->
                                ListItem(
                                    modifier = Modifier.clickable {
                                        showEditGroupDialog(
                                            context = context,
                                            group = group,
                                            onGroupUpdated = {
                                                groups = loadGroups().filter { !isAllTab(it.id) }
                                            },
                                            onGroupDeleted = {
                                                groups = loadGroups().filter { !isAllTab(it.id) }
                                            }
                                        )
                                    },
                                    headlineContent = { Text(group.name) },
                                    trailingContent = {
                                        Icon(
                                            imageVector = MaterialSymbols.Outlined.Settings,
                                            contentDescription = "配置分组",
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                )
                            }
                        }
                    }
                },
                dismissButton = { TextButton(onDismiss) { Text("取消") } },
                confirmButton = {
                    Button(onClick = {
                        val wasEnabled = isEnabled
                        isEnabled = masterEnabled
                        // When disabling the master switch, reload the conversation list so the
                        // tab bar and filter are removed in real-time without requiring a restart.
                        if (wasEnabled && !masterEnabled) {
                            WeConversationApi.reloadConversations()
                        }
                        showToast("设置已保存")
                        onDismiss()
                    }) { Text("保存") }
                }
            )
        }
    }

    /** 把「选中态 + 过滤谓词 + 折叠展开策略」一次性同步到对象状态（不含列表刷新）。 */
    private fun setActiveGroup(group: ChatGroup?) {
        val active = group?.takeIf { !isAllTab(it.id) }
        activeGroupId = active?.id
        // 展开策略对所有分组类型生效。以前只给 MANUAL/SQL 开，导致「群聊分组」这类预置分组里
        // 挂在归拢文件夹下的群根本出不来（它们的 parentRef 指向 wekit_folder_*，被微信原生条件排除）。
        expandFoldedMembers = active != null
        activePredicate = active?.let { buildGroupPredicate(it) }
    }

    private fun selectTab(group: ChatGroup?) {
        // Resolve the predicate here, on the main thread, NOT inside the query hook: preset/SQL
        // groups need a DB read to materialize their member list, and doing that while WeChat is
        // already running the list query would nest reads on the same path.
        // The "全部" tab (or a null group) applies no filter.
        setActiveGroup(group)
        // No DB writes: reloadConversations re-runs the list query on the main thread, and our
        // query hook injects the new filter, so the visible rows change without touching any row.
        WeConversationApi.reloadConversations()
    }

    /**
     * Translates a group definition into a SQL predicate over rconversation. Preset groups use a
     * live LIKE so newly-arrived chats appear without re-selecting the tab; manual / SQL groups
     * resolve to an explicit username set. A missing group or an empty member set yields "0" (match
     * nothing) rather than null, so an empty group shows an empty list instead of everything.
     */
    private fun buildGroupPredicate(group: ChatGroup?): String {
        group ?: return "0"
        return when (group.type) {
            GroupType.PRESET_UNREAD -> "rconversation.unReadCount>0 OR rconversation.unReadMuteCount>0"
            GroupType.PRESET_GROUPS -> "rconversation.username LIKE '%@chatroom'"
            GroupType.PRESET_OFFICIALS -> OFFICIAL_PREDICATE
            GroupType.MANUAL -> membersInClause(normalizeMemberIds(group.members))
            GroupType.SQL -> membersInClause(resolveGroupMembers(group))
        }
    }

    /**
     * 「公众号」tab 的谓词。
     *
     * 8.0.x 起微信把订阅号 / 服务号折叠成两个聚合入口，它们在 rconversation 里就是两行会话
     * （username 分别是 `officialaccounts` / `service_officialaccounts`），不带 `gh_` 前缀。
     * 只写 `LIKE 'gh_%'` 就只剩那些仍以独立会话存在的公众号（多数是用户手动置顶的，比如
     * 微信支付、微信运动），其他全被挡在 tab 外 —— 看起来像「自动所有公众号不生效」。
     *
     * 把两个聚合入口一并纳入：它们本来就是首页列表里的真实行，选中后点进去就是微信原生的
     * 订阅号消息 / 服务号消息盒子，不需要额外接管点击。
     *
     * `message_fold`（消息折叠）不属于公众号，`photoaccounts`（视频号）也不在此 tab 的语义内，
     * 故不列入；要扩展直接往集合里加即可。
     */
    private val officialContainers = listOf("officialaccounts", "service_officialaccounts")

    private val OFFICIAL_PREDICATE: String by lazy {
        "rconversation.username LIKE 'gh_%' OR rconversation.username IN (" +
            officialContainers.joinToString(",") { "'${it.replace("'", "''")}'" } + ")"
    }

    private fun membersInClause(members: List<String>): String {
        val cleaned = members.filter { it.isNotBlank() }.distinct()
        if (cleaned.isEmpty()) return "0"
        val list = cleaned.joinToString(",") { "'${it.replace("'", "''")}'" }
        return "rconversation.username IN ($list)"
    }

    /**
     * 把分组成员 ID 归一化成 rconversation.username。
     * SQL IN 匹配不到只会静默消失（表现为「加进分组的好友/群聊不显示」）：
     * 历史数据可能混入别名等无法匹配 talker 的值，这里在过滤前统一用 rcontact 解析一次。
     */
    private fun normalizeMemberIds(members: List<String>): List<String> {
        val cleaned = members.filter { it.isNotBlank() }.distinct()
        if (cleaned.isEmpty() || !WeDatabaseApi.isReady) return cleaned
        return runCatching {
            val ph = cleaned.joinToString(",") { "?" }
            val args = (cleaned + cleaned).toTypedArray()
            val resolved = WeDatabaseApi.rawQuery(
                "SELECT username FROM rcontact WHERE username IN ($ph) OR alias IN ($ph)",
                args as Array<Any>?
            ).use { c ->
                val out = mutableListOf<String>()
                val idx = c.getColumnIndex("username")
                while (c.moveToNext()) out += c.getString(idx)
                out
            }
            val unmatched = cleaned.filter { it !in resolved }
            if (unmatched.isNotEmpty()) {
                WeLogger.w(TAG, "group members not resolvable to username: $unmatched")
            }
            (resolved + cleaned.filter { it.contains("@") }).distinct()
        }.getOrElse { cleaned }
    }

    // The homepage conversation-list cursor does NOT flow through the standard
    // SQLiteDatabase.rawQuery path that WeDatabaseListenerApi hooks; WeChat builds it through its
    // own SQLite wrapper (n3 -> i0.a(sql, args, int)). We hook that wrapper directly, the same
    // chokepoint AggregateChats uses, and append our tab predicate to the SQL before it runs.
    private fun hookConversationListQuery() {
        if (methodSqliteWrapperRawQuery.isPlaceholder) {
            WeLogger.w(TAG, "SQLite wrapper query method not resolved; tab filtering disabled")
            return
        }
        methodSqliteWrapperRawQuery.hookBefore {
            val sql = args.firstOrNull() as? String ?: return@hookBefore
            rewriteConversationListSql(sql)?.let { args[0] = it }
        }
    }

    // Returns the rewritten SQL, or null to leave it untouched (all non-list queries and "全部").
    private fun rewriteConversationListSql(sql: String): String? {
        val predicate = activePredicate
        // 诊断：把「返回首页那一轮」的判定链完整记下来（SQL 形态 / 谓词在不在 / 分组 id / 是否展开 / 是否认成根查询）。
        // 按「形态+状态」做指纹，状态一变立刻记一条；同一状态最快 1.5s 一条。
        val shape = sqlShape(sql)
        DiagLog.once(
            key = "grp.sql",
            minGapMs = 1_500L,
            sig = "$shape|${predicate != null}|$expandFoldedMembers|${activeGroupId ?: "-"}",
        ) {
            "looksLike=${looksLikeConversationListQuery(sql)} predicate=${predicate != null} " +
                "group=${activeGroupId ?: "-"} expand=$expandFoldedMembers root=${isRootListQuery(sql)} " +
                "shape=$shape"
        }
        if (predicate == null) return null
        // 微信 8.0.80 的会话列表是两段式：先用 `SELECT username, parentRef FROM rconversation`
        // 建一张"谁属于哪个盒子"的映射再把成员折成一行，再查明细。我们注入的 CASE 只作用在明细上，
        // 改不到这张映射，于是"点开一个订阅号返回后它被折回盒子、行就没了"。
        // 这条只在分组生效时接管，且只改 parentRef 列的投影（不动条件），避免把盒内查询弄空。
        if (isConversationFoldMapQuery(sql)) {
            val rewritten = nullParentRefForGroup(sql, "($predicate)")
            DiagLog.once("grp.fold", 1_000L, sqlShape(sql)) {
                "fold-map taken over: len=${sql.length}->${rewritten.length} head=" + rewritten.take(400)
            }
            return rewritten
        }
        // 微信拼「公众号盒子」的子项列表时直接按真实 parentRef 反查：
        //   select * from rconversation where parentRef = 'conversationboxservice' ... order by ...
        // 这条读的是库里的 parentRef，不是我们改过的投影列 —— 组内成员因此仍会被收进盒子，
        // 表现就是「点订阅号返回后该行消失、盒子出现」（diag#4 日志实测 33 次漏网）。
        // 只把组内成员从盒子里摘出去：它们已经被上面的 CASE 抬到根级，不会丢，只是不再被折叠。
        if (isBoxChildrenQuery(sql)) {
            val rewritten = excludeGroupMembers(sql, "($predicate)")
            DiagLog.once("grp.box", 1_000L, sqlShape(sql)) {
                "box-children excluded: len=${sql.length}->${rewritten.length} tail=" + rewritten.takeLast(160)
            }
            return rewritten
        }
        // 剩下的同类查询：一律把「组员的 parentRef」投影成 NULL（等同顶层），
        // 与明细查询里的 CASE 保持同一套归属判定 —— 让微信两次归属计算看到同一份结果。
        if (isParentRefReadQuery(sql)) {
            val rewritten = nullParentRefForGroup(sql, "($predicate)")
            DiagLog.once("grp.read", 1_000L, sqlShape(sql)) {
                "parentRef lifted: len=${sql.length}->${rewritten.length} shape=" + sqlShape(sql)
            }
            return rewritten
        }
        if (!looksLikeConversationListQuery(sql)) {
            // 谓词在但这条 SQL 不像主页列表查询：以前完全静默，排查「分组切过去没有效果」无从下手。
            // 诊断版做了限流，同一形态 30s 内只记一条，避免日志被这类查询刷满。
            if (sql.contains("rconversation", ignoreCase = true)) {
                DiagLog.once("grp.skip", minGapMs = 30_000L, sig = shape) {
                    "skipped shape=$shape sql=" + sql.take(400)
                }
            }
            return null
        }

        // 诊断：一次性把 rconversation 里所有非空 parentRef 的取值和计数打出来 ——
        // 8.0.80 到底把订阅号/服务号/群折进哪个容器，全靠这一条定案。
        dumpParentRefsOnce()
        val hidden = if (HideContacts.isEnabled) HideContacts.hiddenContacts else emptySet()
        var hiddenClause = if (hidden.isEmpty()) {
            ""
        } else {
            " AND rconversation.username NOT IN (" +
                    hidden.joinToString(",") { "'${it.replace("'", "''")}'" } + ")"
        }
        // 「分组内展开归拢会话」开着时，组里只显示展开后的成员，文件夹行本身不再占位。
        if (expandAggregationFolders && isRootListQuery(sql)) {
            hiddenClause += " AND rconversation.username NOT LIKE 'wekit_folder_%'"
        }

        // 手动 / SQL 分组是 username 白名单：顺便把「被折叠进订阅号盒 / 服务号盒」的成员行
        // 投影回根级，否则手选的单个公众号在库里 parentRef 非空，会被微信原生条件先排除掉，
        // 我们后加的 AND 白名单再怎么匹配也捞不回来。
        val baseSql = if (expandFoldedMembers && isRootListQuery(sql)) {
            expandParentRef(
                sql,
                groupCase = " OR ($predicate)",
                includeFolderContainers = expandAggregationFolders,
            )
        } else {
            sql
        }
        // 诊断：这一轮到底写进去了什么（前 260 字符足够看出 where 里有没有 CASE 投影与白名单）
        DiagLog.once(
            key = "grp.inject",
            minGapMs = 1_500L,
            sig = shape + "|" + (baseSql.length - sql.length),
        ) {
            "expanded=${expandFoldedMembers && isRootListQuery(sql)} group=${activeGroupId ?: "-"} " +
                "out=" + baseSql.take(260)
        }
        return injectCondition(baseSql, "($predicate)$hiddenClause")
    }

    private var parentRefDumped = false

    /** 诊断用：打一次 parentRef 容器分布 + 明细（不改任何行为）。 */
    private fun dumpParentRefsOnce() {
        if (parentRefDumped) return
        parentRefDumped = true
        runCatching {
            val dist = StringBuilder()
            WeDatabaseApi.rawQuery(
                "SELECT parentRef, count(*) FROM rconversation WHERE IFNULL(parentRef,'') != '' GROUP BY parentRef"
            ).use { c ->
                while (c.moveToNext()) dist.append(c.getString(0)).append('=').append(c.getInt(1)).append("; ")
            }
            val rows = StringBuilder()
            WeDatabaseApi.rawQuery(
                "SELECT username, parentRef FROM rconversation WHERE IFNULL(parentRef,'') != '' LIMIT 40"
            ).use { c ->
                while (c.moveToNext()) rows.append(c.getString(0)).append("->").append(c.getString(1)).append("; ")
            }
            DiagLog.once("grp.prefs", 5_000L, "dump") {
                "容器分布: $dist || 明细(前40): $rows"
            }
        }.onFailure { WeLogger.w(TAG, "dump parentRef 失败", it) }
    }

    /** 把 SQL 里的字面量/数字抹掉，只留结构，用来给日志归类（不参与任何判定）。 */
    private fun sqlShape(sql: String): String {
        val sb = StringBuilder(sql.length)
        var inString = false
        var lastSpace = false
        for (c in sql) {
            when {
                c == '\'' -> inString = !inString
                inString -> Unit
                c.isDigit() -> Unit
                c.isLetterOrDigit() || c == '_' || c == '.' -> {
                    sb.append(c); lastSpace = false
                }
                else -> {
                    if (!lastSpace) { sb.append(' '); lastSpace = true }
                }
            }
        }
        return sb.toString().trim().take(180)
    }

    // 8.0.x 把订阅号 / 服务号 / 视频号折叠成父容器，成员行仍在 rconversation 里，只是
    // parentRef 指向容器；微信首页根查询的 WHERE 形如 `((parentRef is null) or (parentRef in (...)))`，
    // 于是这些行被排除在首页列表之外。
    private val parentContainersSql =
        "'officialaccounts','service_officialaccounts','photoaccounts','message_fold'"

    /** 对话归拢生成的文件夹容器前缀（成员 parentRef 指向 wekit_folder_<id>）。 */
    private val folderContainerLike = "'wekit_folder_%'"

    /**
     * 只对「根级列表查询」做展开，避免误伤盒内查询。
     *
     * 根查询形如 `((parentRef is null) or (parentRef in (...)))`；盒内查询形如
     * `parentRef='officialaccounts'`（无 `is null`）。后者若被展开，条件会退回「只剩容器行本身」，
     * 点开订阅号盒就是一片空白 —— 所以形态不认识就原样放过，宁可少展开也不破坏原查询。
     */
    private fun isRootListQuery(sql: String): Boolean {
        val lower = sql.lowercase()
        if (!lower.contains("parentref")) return false
        return lower.contains("parentref is null") ||
                lower.contains("ifnull(parentref")
    }

    /**
     * 把 SQL 里的 `parentRef` 表达式投影成「折叠容器视为根级」：
     * `CASE WHEN parentRef IN (容器) OR parentRef LIKE 'wekit_folder_%' OR (本组谓词) THEN NULL ELSE parentRef END`。
     *
     * 归拢文件夹要和微信四容器一样被抬平：否则「单独加进分组、同时又挂在别的归拢文件夹下」的群
     * 会被当成别人的子行，分组里根本出不来；本组谓词那一条则让「组员即使在盒子里也按顶层渲染」。
     *
     * 只改写标识符本身（跳过单引号字符串字面量），原条件不论写成 `parentRef is null` 还是
     * `IFNULL(parentRef,'')` 都能被这一步"骗过"。
     */
    private fun expandParentRef(
        sql: String,
        groupCase: String = "",
        includeFolderContainers: Boolean = true,
    ): String {
        val out = StringBuilder(sql.length + 128)
        var i = 0
        var inString = false
        while (i < sql.length) {
            val c = sql[i]
            if (c == '\'') {
                inString = !inString
                out.append(c)
                i++
                continue
            }
            if (!inString && (c.isLetter() || c == '_' || c == '.')) {
                var j = i
                while (j < sql.length &&
                    (sql[j].isLetterOrDigit() || sql[j] == '_' || sql[j] == '.')
                ) j++
                val token = sql.substring(i, j)
                if (token.substringAfterLast('.').equals("parentRef", ignoreCase = true)) {
                    out.append("(CASE WHEN ").append(token)
                        .append(" IN (").append(parentContainersSql)
                        .append(")")
                    if (includeFolderContainers) {
                        out.append(" OR ").append(token).append(" LIKE ").append(folderContainerLike)
                    }
                    out.append(groupCase).append(" THEN NULL ELSE ").append(token).append(" END)")
                } else {
                    out.append(token)
                }
                i = j
                continue
            }
            out.append(c)
            i++
        }
        return out.toString()
    }

    /**
     * 任何「读 rconversation 且带 parentRef」的 SELECT —— 包括
     * `SELECT rcontact.* FROM rcontact,rconversation WHERE ... ((parentRef is null) or (parentRef in ('', 'message_fold')))`、
     * `SELECT rconversation.username, ... inner join rcontact ... (parentRef is null or parentRef = '')`、
     * `select unReadCount, parentRef from rconversation where username = ?`，
     * 以及建折叠映射的 `select username, parentRef from rconversation`。
     * 它们都绕过明细查询的投影列，直接读库里的真实 parentRef —— diag#4 日志里这类查询一共 130+ 次，
     * 是「点订阅号/服务号/归拢文件夹返回后行消失、盒子冒出来」的另一半根因。
     */
    private fun isParentRefReadQuery(sql: String): Boolean {
        val lower = sql.trimStart().lowercase()
        if (!lower.startsWith("select")) return false
        if (!lower.contains("rconversation")) return false
        return lower.contains("parentref")
    }

    /**
     * 「公众号盒子」的成员列表查询：`select * from rconversation where parentRef = 'conversationboxservice'`。
     * 它按库里的真实 parentRef 反查子项，绕过了我们的投影改写。
     */
    private fun isBoxChildrenQuery(sql: String): Boolean {
        val lower = sql.lowercase()
        return lower.contains("from rconversation") &&
            lower.contains("parentref = 'conversationboxservice'")
    }

    /** 在 SQL 的 ORDER BY / LIMIT 之前插入一个条件，避免破坏查询尾部。 */
    private fun excludeGroupMembers(sql: String, predicate: String): String {
        val cond = " AND NOT ($predicate)"
        val lower = sql.lowercase()
        val tail = listOf(" order by ", " limit ")
            .map { lower.lastIndexOf(it) }
            .filter { it >= 0 }
            .minOrNull()
        return if (tail == null) sql + cond else sql.substring(0, tail) + cond + sql.substring(tail)
    }

    private fun isConversationFoldMapQuery(sql: String): Boolean {
        val lower = sql.lowercase()
        if (!lower.contains("from rconversation")) return false
        if (!lower.contains("parentref")) return false
        if (lower.contains("conversationtime") || lower.contains("unreadcount")) return false
        if (lower.contains("digestuser")) return false
        if (lower.contains("order by")) return false
        return lower.contains("parentref is null") || lower.contains("ifnull(parentref")
    }

    /** 把 parentRef 这一列投影成「本组成员视为没有父容器」：不改 WHERE，只改列值。 */
    private fun nullParentRefForGroup(sql: String, groupCondition: String): String {
        val out = StringBuilder(sql.length + 160)
        var i = 0
        var inString = false
        while (i < sql.length) {
            val c = sql[i]
            if (c == '\'') {
                inString = !inString
                out.append(c)
                i++
                continue
            }
            if (!inString && (c.isLetter() || c == '_' || c == '.')) {
                var j = i
                while (j < sql.length &&
                    (sql[j].isLetterOrDigit() || sql[j] == '_' || sql[j] == '.')
                ) j++
                val token = sql.substring(i, j)
                if (token.substringAfterLast('.').equals("parentRef", ignoreCase = true)) {
                    out.append("(CASE WHEN ").append(groupCondition)
                        .append(" THEN NULL ELSE ").append(token).append(" END)")
                } else {
                    out.append(token)
                }
                i = j
                continue
            }
            out.append(c)
            i++
        }
        return out.toString()
    }

    private fun looksLikeConversationListQuery(sql: String): Boolean {
        val lower = sql.lowercase()
        if (!lower.contains("select")) return false
        if (!lower.contains("from rconversation")) return false
        // Don't touch AggregateChats folder-container queries (scoped to a wcxlc_folder_ parentRef)
        // or WeChat's own conversation-box container; the tabs only apply to the homepage list.
        if (lower.contains(ConversationAggregation.FOLDER_PREFIX) ||
            lower.contains("conversationboxservice")) return false
        // The homepage list query is the one carrying per-conversation display columns; ignore
        // aggregate/count/single-row lookups so we don't corrupt unrelated reads.
        return lower.contains("conversationtime") &&
                lower.contains("unreadcount") &&
                lower.contains("digestuser")
    }

    // Insert an extra WHERE predicate before any ORDER BY / GROUP BY / LIMIT tail, joining with the
    // existing WHERE when present. Mirrors AggregateChats.appendParentRefFilter.
    private fun injectCondition(sql: String, condition: String): String {
        val insertionPoint = listOf(" order by ", " group by ", " limit ")
            .map { sql.indexOf(it, ignoreCase = true) }
            .filter { it >= 0 }
            .minOrNull() ?: sql.length
        val head = sql.substring(0, insertionPoint)
        val tail = sql.substring(insertionPoint)
        val connector = if (head.contains(" where ", ignoreCase = true)) " AND " else " WHERE "
        return "$head$connector$condition$tail"
    }

    private const val TAG = "ConversationGrouping"

    private val methodOnTabCreate by dexMethod {
        matcher {
            declaredClass = "com.tencent.mm.ui.conversation.MainUI"
            usingEqStrings("MicroMsg.MainUI", "onTabCreate, %d")
        }
    }

    // WeChat's SQLite wrapper query: i0.a(String sql, String[] args, int) -> Cursor. Same anchor
    // AggregateChats uses to intercept the homepage/folder list queries.
    private val methodSqliteWrapperRawQuery by dexMethod(allowFailure = true) {
        matcher {
            modifiers = JavaModifier.PUBLIC
            usingEqStrings("DB IS CLOSED ! {%s}")
            paramTypes("java.lang.String", "java.lang.String[]", "int")
            returnType("android.database.Cursor")
        }
    }

    // ----------------------------------------------------------------------------------------------
    // Tab bar UI
    // ----------------------------------------------------------------------------------------------

    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun ConversationTabs(
        groups: List<ChatGroup>,
        selectedGroupId: String,
        onTabSelected: (String) -> Unit,
        onCreateGroup: () -> Unit,
        onEditGroup: (ChatGroup) -> Unit,
        onDeleteGroup: (ChatGroup) -> Unit,
        onReorder: (List<String>) -> Unit,
        modifier: Modifier = Modifier,
        containerColor: Color = if (isSystemInDarkTheme()) Color(0xFF111111) else Color(0xFFEDEDED),
    ) {
        var menuForGroupId by remember { mutableStateOf<String?>(null) }
        // Sort (edit) mode: tabs jiggle in place and can be long-pressed to drag-reorder.
        var sortMode by remember { mutableStateOf(false) }
        // The working order while sorting. Seeded from `groups` on entry and mutated live as the
        // user drags; committed via onReorder only when the check button is tapped.
        var order by remember { mutableStateOf(groups.map { it.id }) }

        // Keep the working order in sync while NOT sorting (groups added/removed/edited elsewhere).
        LaunchedEffect(groups, sortMode) {
            if (!sortMode) order = groups.map { it.id }
        }

        val orderedGroups = remember(order, groups) {
            val byId = groups.associateBy { it.id }
            order.mapNotNull { byId[it] }
        }

        Box(
            modifier = modifier
                .fillMaxWidth()
                .background(containerColor)
        ) {
            if (sortMode) {
                SortableTabsRow(
                    groups = orderedGroups,
                    onMove = { from, to ->
                        order = order.toMutableList().apply { add(to, removeAt(from)) }
                    }
                )
            } else {
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(
                        space = 8.dp,
                        alignment = Alignment.CenterHorizontally
                    ),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    items(orderedGroups, key = { it.id }) { group ->
                        val allTab = isAllTab(group.id)
                        Box {
                            GroupTab(
                                label = group.name,
                                selected = selectedGroupId == group.id,
                                onClick = { onTabSelected(group.id) },
                                onLongClick = { menuForGroupId = group.id }
                            )

                            DropdownMenu(
                                expanded = menuForGroupId == group.id,
                                onDismissRequest = { menuForGroupId = null }
                            ) {
                                DropdownMenuItem(
                                    text = { Text("新建") },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = MaterialSymbols.Outlined.Add,
                                            contentDescription = "新建分组",
                                            modifier = Modifier.size(20.dp)
                                        )
                                    },
                                    onClick = {
                                        menuForGroupId = null
                                        onCreateGroup()
                                    }
                                )
                                // The fixed "全部" tab can be reordered but never edited or deleted.
                                if (!allTab) {
                                    DropdownMenuItem(
                                        text = { Text("编辑") },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = MaterialSymbols.Outlined.Edit,
                                                contentDescription = "编辑",
                                                modifier = Modifier.size(20.dp)
                                            )
                                        },
                                        onClick = {
                                            menuForGroupId = null
                                            onEditGroup(group)
                                        }
                                    )
                                }
                                DropdownMenuItem(
                                    text = { Text("排序") },
                                    leadingIcon = {
                                        Icon(
                                            imageVector = MaterialSymbols.Outlined.Swap_vert,
                                            contentDescription = "排序",
                                            modifier = Modifier.size(20.dp)
                                        )
                                    },
                                    onClick = {
                                        menuForGroupId = null
                                        order = groups.map { it.id }
                                        sortMode = true
                                    }
                                )
                                if (!allTab) {
                                    DropdownMenuItem(
                                        text = { Text("删除") },
                                        leadingIcon = {
                                            Icon(
                                                imageVector = MaterialSymbols.Outlined.Delete,
                                                contentDescription = "删除",
                                                modifier = Modifier.size(20.dp)
                                            )
                                        },
                                        onClick = {
                                            menuForGroupId = null
                                            onDeleteGroup(group)
                                        }
                                    )
                                }
                            }
                        }
                    }

                }
            }

            // In sort mode the trailing "+" turns into a "✓" that commits the new order. Overlaid on
            // the right so it stays put regardless of how far the row scrolls.
            if (sortMode) {
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 12.dp)
                        .background(containerColor, CircleShape)
                ) {
                    IconButton(
                        onClick = {
                            onReorder(order)
                            sortMode = false
                            showToast("已保存排序")
                        },
                        colors = androidx.compose.material3.IconButtonDefaults.filledTonalIconButtonColors()
                    ) {
                        Icon(
                            imageVector = MaterialSymbols.Outlined.Check,
                            contentDescription = "保存排序",
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }
            }
        }
    }

    /**
     * The row shown while sorting: every tab jiggles in place (iOS home-screen editing feel), and a
     * long-press on any tab picks it up so dragging left/right reorders the row. Reordering mutates
     * the caller's working order via [onMove]; nothing is persisted until the ✓ button is tapped.
     *
     * We build our own drag handling rather than using a LazyRow so we can control the pickup +
     * live swap ourselves; the tab count is small so a plain Row of measured widths is fine.
     */
    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun SortableTabsRow(
        groups: List<ChatGroup>,
        onMove: (from: Int, to: Int) -> Unit,
    ) {
        val listState = rememberLazyListState()
        val scope = rememberCoroutineScope()

        // Drag state, all read live inside a single row-level gesture detector so nothing captures a
        // stale `groups` snapshot:
        //  - draggingIndex: the position of the picked-up tab, updated as it swaps past neighbours.
        //  - initialOffset: the tab's layout offset at pickup (fixed for the whole drag).
        //  - draggedDelta: raw accumulated finger movement on X since pickup.
        // The tab's visual translation is initialOffset + draggedDelta - itsCurrentLayoutOffset, so a
        // swap that shifts the layout is compensated automatically without rebasing draggedDelta.
        var draggingIndex by remember { mutableIntStateOf(-1) }
        var initialOffset by remember { mutableIntStateOf(0) }
        var draggedDelta by remember { mutableFloatStateOf(0f) }

        // Drop-settle animation: on release the tab keeps its visual offset and springs it back to 0
        // (its slot), instead of teleporting. settleIndex marks which slot owns settleAnim.
        var settleIndex by remember { mutableIntStateOf(-1) }
        val settleAnim = remember { Animatable(0f) }

        // The dragged tab's live layout info (found by its current index, which we keep updated).
        fun offsetForIndex(index: Int): Float {
            val item = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == index }
                ?: return 0f
            return initialOffset + draggedDelta - item.offset
        }

        LazyRow(
            state = listState,
            // Reordering replaces scrolling in sort mode; disabling user scroll stops the drag from
            // fighting the list's own horizontal scroll gesture. We auto-scroll near the edges below.
            userScrollEnabled = false,
            modifier = Modifier
                .fillMaxWidth()
                .pointerInput(Unit) {
                    detectDragGesturesAfterLongPress(
                        onDragStart = { offset ->
                            // Hit-test the touch against the live layout to pick up the right tab.
                            val hit = listState.layoutInfo.visibleItemsInfo.firstOrNull {
                                offset.x.toInt() in it.offset..it.offset + it.size
                            }
                            if (hit != null) {
                                draggingIndex = hit.index
                                initialOffset = hit.offset
                                draggedDelta = 0f
                            }
                        },
                        onDragEnd = {
                            val landed = draggingIndex
                            val from = offsetForIndex(landed)
                            draggingIndex = -1
                            // Spring the residual offset back to the slot so the tab glides home.
                            if (landed >= 0) scope.launch {
                                settleIndex = landed
                                settleAnim.snapTo(from)
                                settleAnim.animateTo(
                                    0f,
                                    spring(
                                        dampingRatio = Spring.DampingRatioLowBouncy,
                                        stiffness = Spring.StiffnessMedium
                                    )
                                )
                                settleIndex = -1
                            }
                        },
                        onDragCancel = { draggingIndex = -1 },
                        onDrag = { change, amount ->
                            change.consume()
                            if (draggingIndex < 0) return@detectDragGesturesAfterLongPress
                            draggedDelta += amount.x
                            val info = listState.layoutInfo.visibleItemsInfo
                            val cur = info.firstOrNull { it.index == draggingIndex }
                                ?: return@detectDragGesturesAfterLongPress
                            // Center of the dragged tab as it currently sits under the finger.
                            val center = (cur.offset + offsetForIndex(draggingIndex) + cur.size / 2f).toInt()
                            val target = info.firstOrNull { other ->
                                other.index != draggingIndex &&
                                        center in other.offset..other.offset + other.size
                            }
                            if (target != null) {
                                onMove(draggingIndex, target.index)
                                draggingIndex = target.index
                            }
                        }
                    )
                },
            // Leave room on the right for the overlaid ✓ button.
            contentPadding = PaddingValues(
                start = 12.dp, end = 56.dp, top = 8.dp, bottom = 8.dp
            ),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            items(groups.size, key = { groups[it].id }) { index ->
                val group = groups[index]
                val dragging = index == draggingIndex
                val settling = index == settleIndex

                JiggleTab(
                    label = group.name,
                    // Keep the lift look through the settle so scale eases out alongside the glide.
                    dragging = dragging || settling,
                    // Offset the jiggle phase by index so neighbouring tabs aren't perfectly in sync.
                    phaseIndex = index,
                    // Read at draw time so a swap-induced layout shift is reflected without a
                    // recomposition-timing gap. While dragging: follow the finger. While settling:
                    // the spring value. Otherwise: 0 (its slot).
                    dragOffsetX = {
                        when {
                            dragging -> offsetForIndex(index)
                            settling -> settleAnim.value
                            else -> 0f
                        }
                    },
                    modifier = Modifier
                        .zIndex(if (dragging || settling) 1f else 0f)
                        // Neighbours springing aside to make room animate their placement smoothly
                        // instead of jumping. The dragged tab is excluded (it tracks the finger).
                        .then(if (dragging || settling) Modifier else Modifier.animateItem())
                )
            }
        }

        // Auto-scroll the row when the dragged tab is pushed near either edge.
        LaunchedEffect(Unit) {
            snapshotFlow { if (draggingIndex >= 0) draggedDelta else Float.NaN }.collect { delta ->
                if (delta.isNaN()) return@collect
                val info = listState.layoutInfo
                val cur = info.visibleItemsInfo.firstOrNull { it.index == draggingIndex } ?: return@collect
                val center = cur.offset + offsetForIndex(draggingIndex) + cur.size / 2f
                val edge = 64
                when {
                    center < info.viewportStartOffset + edge && listState.canScrollBackward ->
                        scope.launch { listState.scrollBy(-12f) }

                    center > info.viewportEndOffset - edge && listState.canScrollForward ->
                        scope.launch { listState.scrollBy(12f) }
                }
            }
        }
    }

    @OptIn(ExperimentalFoundationApi::class)
    @Composable
    private fun GroupTab(
        label: String,
        selected: Boolean,
        onClick: () -> Unit,
        onLongClick: () -> Unit,
    ) {
        val backgroundColor = if (selected) {
            MaterialTheme.colorScheme.primary
        } else {
            MaterialTheme.colorScheme.surfaceContainerHighest
        }
        val contentColor = if (selected) {
            MaterialTheme.colorScheme.onPrimary
        } else {
            MaterialTheme.colorScheme.onSurfaceVariant
        }

        Surface(
            color = backgroundColor,
            contentColor = contentColor,
            shape = CircleShape
        ) {
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .combinedClickable(onClick = onClick, onLongClick = onLongClick)
                    .padding(horizontal = 18.dp, vertical = 9.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                    )
                )
            }
        }
    }

    /**
     * A tab pill in sort mode: continuously rotates a couple degrees back and forth (the iOS
     * home-screen "jiggle"), lifts and enlarges slightly while being dragged, and follows the
     * finger horizontally via [dragOffsetX].
     */
    @Composable
    private fun JiggleTab(
        label: String,
        dragging: Boolean,
        phaseIndex: Int,
        dragOffsetX: () -> Float,
        modifier: Modifier = Modifier,
    ) {
        val transition = rememberInfiniteTransition(label = "jiggle")
        // Alternate the start phase per index so neighbouring tabs jiggle out of sync.
        val rotation by transition.animateFloat(
            initialValue = -2.5f,
            targetValue = 2.5f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 160, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse,
                initialStartOffset = StartOffset(if (phaseIndex % 2 == 0) 0 else 80)
            ),
            label = "rotation"
        )

        // Spring the lift scale up/down so picking up and dropping ease in and out.
        val scale by animateFloatAsState(
            targetValue = if (dragging) 1.1f else 1f,
            animationSpec = spring(
                dampingRatio = Spring.DampingRatioNoBouncy,
                stiffness = Spring.StiffnessMedium
            ),
            label = "scale"
        )
        // Fade the jiggle out while lifted rather than cutting it dead.
        val jiggleDamp by animateFloatAsState(
            targetValue = if (dragging) 0f else 1f,
            animationSpec = tween(durationMillis = 150),
            label = "jiggleDamp"
        )

        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHighest,
            contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            shape = CircleShape,
            modifier = modifier.graphicsLayer {
                rotationZ = rotation * jiggleDamp
                translationX = dragOffsetX()
                scaleX = scale
                scaleY = scale
            }
        ) {
            Box(
                modifier = Modifier
                    .clip(CircleShape)
                    .padding(horizontal = 18.dp, vertical = 9.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelLarge
                )
            }
        }
    }

    // ----------------------------------------------------------------------------------------------
    // Group configuration UI (copied 1:1 from AggregateChats' folder editor)
    // ----------------------------------------------------------------------------------------------

    private fun showCreateGroupDialog(context: Context, onGroupCreated: () -> Unit) {
        showComposeDialog(context) {
            GroupEditorDialog(
                title = "新建分组",
                group = null,
                onDismiss = onDismiss,
                onSave = { group ->
                    val current = loadGroups()
                    saveGroups(current + group)
                    onGroupCreated()
                    onDismiss()
                }
            )
        }
    }

    private fun showEditGroupDialog(
        context: Context,
        group: ChatGroup,
        onGroupUpdated: () -> Unit,
        onGroupDeleted: () -> Unit
    ) {
        showComposeDialog(context) {
            GroupEditorDialog(
                title = "编辑分组",
                group = group,
                onDismiss = onDismiss,
                onDelete = {
                    val current = loadGroups()
                    saveGroups(current.filterNot { it.id == group.id })
                    onGroupDeleted()
                    onDismiss()
                },
                onSave = { updated ->
                    val current = loadGroups()
                    saveGroups(current.map { if (it.id == updated.id) updated else it })
                    onGroupUpdated()
                    onDismiss()
                }
            )
        }
    }

    @Composable
    private fun GroupEditorDialog(
        title: String,
        group: ChatGroup?,
        onDismiss: () -> Unit,
        onDelete: (() -> Unit)? = null,
        onSave: (ChatGroup) -> Unit
    ) {
        val groupId = remember(group) { group?.id ?: newGroupId() }
        var name by remember(group) { mutableStateOf(group?.name ?: "") }
        var members by remember(group) { mutableStateOf(group?.members?.toSet().orEmpty()) }

        var type by remember(group) { mutableStateOf(group?.type ?: GroupType.MANUAL) }
        var selectFields by remember(group) { mutableStateOf(group?.selectFields ?: "r.username") }
        var whereClause by remember(group) { mutableStateOf(group?.whereClause ?: "") }

        val matchedCount = remember(type, members, selectFields, whereClause) {
            val temp = ChatGroup(
                id = groupId,
                name = name,
                members = members.toList(),
                type = type,
                selectFields = selectFields,
                whereClause = whereClause
            )
            getGroupMembers(temp).size
        }

        AlertDialogContent(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(),
            title = { Text(title) },
            text = {
                DefaultColumn {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("分组名称") },
                        singleLine = true
                    )

                    var typeExpanded by remember { mutableStateOf(false) }
                    Column {
                        Text("归拢模式", style = MaterialTheme.typography.labelSmall)
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { typeExpanded = true }
                                .padding(vertical = 8.dp)
                        ) {
                            Text(
                                text = when (type) {
                                    GroupType.MANUAL -> "手动选择"
                                    GroupType.PRESET_UNREAD -> "自动所有未读"
                                    GroupType.PRESET_GROUPS -> "自动所有群聊"
                                    GroupType.PRESET_OFFICIALS -> "自动所有公众号"
                                    GroupType.SQL -> "自定义 SQL 规则"
                                },
                                style = MaterialTheme.typography.bodyLarge
                            )
                        }
                        DropdownMenu(
                            expanded = typeExpanded,
                            onDismissRequest = { typeExpanded = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text("手动选择") },
                                onClick = {
                                    type = GroupType.MANUAL
                                    typeExpanded = false
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("自动所有未读") },
                                onClick = {
                                    type = GroupType.PRESET_UNREAD
                                    typeExpanded = false
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("自动所有群聊") },
                                onClick = {
                                    type = GroupType.PRESET_GROUPS
                                    typeExpanded = false
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("自动所有公众号") },
                                onClick = {
                                    type = GroupType.PRESET_OFFICIALS
                                    typeExpanded = false
                                }
                            )
                            DropdownMenuItem(
                                text = { Text("自定义 SQL 规则") },
                                onClick = {
                                    type = GroupType.SQL
                                    typeExpanded = false
                                }
                            )
                        }
                    }

                    when (type) {
                        GroupType.MANUAL -> {
                            Text("已选择 $matchedCount 个对话")
                            val context = LocalContext.current
                            Button(
                                modifier = Modifier.fillMaxWidth(),
                                onClick = {
                                    showComposeDialog(context) {
                                        // Load contacts asynchronously to avoid blocking the main
                                        // thread and causing scrolling lag in the selection list.
                                        var contacts by remember { mutableStateOf<List<IWeContact>?>(null) }

                                        LaunchedEffect(Unit) {
                                            withContext(Dispatchers.IO) {
                                                contacts = WeDatabaseApi.getContacts()
                                            }
                                        }

                                        val loadedContacts = contacts
                                        if (loadedContacts != null) {
                                            ContactsSelector(
                                                title = "选择对话",
                                                contacts = loadedContacts,
                                                initialSelectedWxIds = members,
                                                onDismiss = this.onDismiss,
                                                onConfirm = {
                                                    members = it
                                                    this.onDismiss()
                                                }
                                            )
                                        } else {
                                            AlertDialogContent(
                                                title = { Text("选择对话") },
                                                text = {
                                                    Box(
                                                        modifier = Modifier
                                                            .fillMaxWidth()
                                                            .height(200.dp),
                                                        contentAlignment = Alignment.Center
                                                    ) {
                                                        CircularProgressIndicator()
                                                    }
                                                },
                                                dismissButton = {
                                                    TextButton(this.onDismiss) { Text("取消") }
                                                }
                                            )
                                        }
                                    }
                                }
                            ) {
                                Text("选择对话")
                            }
                        }

                        GroupType.PRESET_UNREAD -> {
                            Text("自动归拢所有未读对话（当前匹配到 $matchedCount 个对话）")
                        }

                        GroupType.PRESET_GROUPS -> {
                            Text("自动归拢所有群聊（当前匹配到 $matchedCount 个对话）")
                        }

                        GroupType.PRESET_OFFICIALS -> {
                            Text("自动归拢所有公众号（当前匹配到 $matchedCount 个对话）")
                        }

                        GroupType.SQL -> {
                            OutlinedTextField(
                                value = selectFields,
                                onValueChange = { selectFields = it },
                                modifier = Modifier.fillMaxWidth(),
                                label = { Text("SELECT 字段") },
                                singleLine = true
                            )
                            OutlinedTextField(
                                value = whereClause,
                                onValueChange = { whereClause = it },
                                modifier = Modifier.fillMaxWidth(),
                                label = { Text("WHERE 条件") },
                                singleLine = false,
                                maxLines = 4
                            )
                            Text(
                                text = "当前匹配到 $matchedCount 个对话",
                                style = MaterialTheme.typography.bodyMedium
                            )
                            Text(
                                text = "数据源自 rcontact r, img_flag i, rconversation c\n示例: c.unReadCount > 0 AND r.username LIKE '%@chatroom'",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            },
            dismissButton = {
                if (onDelete != null) {
                    TextButton(onDelete) { Text("删除") }
                }
                TextButton(onDismiss) { Text("取消") }
            },
            confirmButton = {
                Button(
                    enabled = name.isNotBlank(),
                    onClick = {
                        val next = ChatGroup(
                            id = groupId,
                            name = name.trim(),
                            members = members.toList().sorted(),
                            type = type,
                            selectFields = selectFields.trim(),
                            whereClause = whereClause.trim()
                        )
                        onSave(next)
                        showToast("已保存")
                    }
                ) { Text("确定") }
            }
        )
    }

    // ----------------------------------------------------------------------------------------------
    // Member resolution & persistence (adapted from AggregateChats)
    // ----------------------------------------------------------------------------------------------

    private fun resolveGroupMembers(group: ChatGroup): List<String> {
        return when (group.type) {
            GroupType.MANUAL -> group.members
            GroupType.PRESET_UNREAD -> {
                runCatching {
                    val result = WeDatabaseApi.executeQuery(
                        "SELECT c.username FROM rconversation c WHERE c.unReadCount > 0 OR c.unReadMuteCount > 0"
                    )
                    result.mapNotNull { it["username"]?.toString() }
                }.getOrElse {
                    WeLogger.e(TAG, "failed to query preset unread", it)
                    emptyList()
                }
            }

            GroupType.PRESET_GROUPS -> {
                runCatching {
                    val result = WeDatabaseApi.executeQuery(
                        "SELECT r.username FROM rcontact r WHERE r.username LIKE '%@chatroom'"
                    )
                    result.mapNotNull { it["username"]?.toString() }
                }.getOrElse {
                    WeLogger.e(TAG, "failed to query preset groups", it)
                    emptyList()
                }
            }

            GroupType.PRESET_OFFICIALS -> {
                runCatching {
                    val result = WeDatabaseApi.executeQuery(
                        "SELECT r.username FROM rcontact r WHERE r.username LIKE 'gh_%'"
                    )
                    result.mapNotNull { it["username"]?.toString() }
                }.getOrElse {
                    WeLogger.e(TAG, "failed to query preset officials", it)
                    emptyList()
                }
            }

            GroupType.SQL -> {
                runCatching {
                    val select = group.selectFields.ifBlank { "r.username" }
                    val where = group.whereClause.ifBlank { "1=1" }
                    val query =
                        "SELECT $select FROM rcontact r LEFT JOIN img_flag i ON r.username = i.username LEFT JOIN rconversation c ON r.username = c.username WHERE $where"
                    val result = WeDatabaseApi.executeQuery(query)
                    result.mapNotNull { row ->
                        val username = row["username"]?.toString()
                        if (username != null) return@mapNotNull username
                        row.values.firstOrNull()?.toString()
                    }
                }.getOrElse {
                    WeLogger.e(TAG, "failed to query custom sql for group ${group.id}", it)
                    emptyList()
                }
            }
        }
    }

    private fun getGroupMembers(group: ChatGroup): List<String> {
        if (group.type == GroupType.MANUAL) {
            return group.members
        }
        val cached = groupMembersCache[group.id]
        if (cached != null) return cached

        if (!WeDatabaseApi.isReady) {
            return emptyList()
        }
        val resolved = resolveGroupMembers(group)
        if (resolved.isNotEmpty()) {
            groupMembersCache[group.id] = resolved
        }
        return resolved
    }

    /** 连带 ContactSelectors 需要: 群聊筛选选项。 */
    fun groupFilterOptions(localizedContext: Context?): List<ChatGroup> = loadGroups()

    private fun loadGroups(): List<ChatGroup> {
        groupsCache?.let { return it }
        val file = groupsFile
        // First run (no config yet): seed the groups that used to be the built-in tabs so the tab
        // bar isn't empty out of the box, then persist them so they're editable / deletable.
        if (!file.exists()) {
            val defaults = defaultGroups()
            saveGroups(defaults)
            return defaults
        }
        // 记录解码过程中是否真的升级了旧前缀，供下方决定是否回写。
        var migratedLegacyPrefix = false
        val groups = runCatching {
            val raw = file.readText()
            DefaultJson.decodeFromString<List<ChatGroup>>(raw)
                .map { group ->
                    group.copy(members = group.members.filter { it.isNotBlank() })
                }
                // 旧品牌时期写入的 id 前缀（wekit_group_*）必须先升级为新前缀，
                // 否则下一行的 isGroupId 判定失败，用户已存的分组会被整批滤掉。
                .map { group ->
                    if (group.id.startsWith(LEGACY_GROUP_PREFIX)) {
                        migratedLegacyPrefix = true
                        group.copy(id = GROUP_PREFIX + group.id.removePrefix(LEGACY_GROUP_PREFIX))
                    } else {
                        group
                    }
                }
                .filter { (isGroupId(it.id) || isAllTab(it.id)) && it.name.isNotBlank() }
        }.onFailure {
            WeLogger.w(TAG, "failed to decode groups config from $groupsFile", it)
        }.getOrDefault(emptyList())
        // 发生过前缀升级才回写，使之只执行一次（幂等）。
        if (migratedLegacyPrefix) {
            WeLogger.i(TAG, "migrated legacy group id prefix to $GROUP_PREFIX")
            saveGroups(groups)
        }
        // Guarantee the fixed "全部" tab is present. Configs written before this tab was orderable
        // won't contain it, so inject it at the front; once the user reorders, its slot persists.
        val withAll = if (groups.any { isAllTab(it.id) }) groups else listOf(allTab()) + groups
        groupsCache = withAll
        return withAll
    }

    // The groups seeded on first run, matching the tabs this feature used to hardcode
    // (minus 全部, which is the fixed non-deletable tab, and 好友).
    private fun defaultGroups(): List<ChatGroup> {
        // Distinct ids so each row is independently editable / deletable. The fixed "全部" tab leads
        // by default but can be dragged elsewhere.
        val base = System.currentTimeMillis()
        return listOf(
            allTab(),
            ChatGroup(id = "$GROUP_PREFIX${base}", name = "未读", type = GroupType.PRESET_UNREAD),
            ChatGroup(id = "$GROUP_PREFIX${base + 1}", name = "群聊", type = GroupType.PRESET_GROUPS),
            ChatGroup(id = "$GROUP_PREFIX${base + 2}", name = "公众号", type = GroupType.PRESET_OFFICIALS)
        )
    }

    private fun saveGroups(groups: List<ChatGroup>) {
        groupsCache = groups
        groupMembersCache.clear()
        runCatching {
            val raw = DefaultJson.encodeToString(groups)
            groupsFile.writeText(raw)
        }.onFailure {
            WeLogger.w(TAG, "failed to save groups to $groupsFile", it)
        }
    }

    private fun groupById(groupId: String): ChatGroup? {
        return loadGroups().firstOrNull { it.id == groupId }
    }

    private fun newGroupId(): String = "$GROUP_PREFIX${System.currentTimeMillis()}"

    private fun isGroupId(value: String): Boolean = value.startsWith(GROUP_PREFIX)

    enum class GroupType {
        MANUAL,
        PRESET_UNREAD,
        PRESET_GROUPS,
        PRESET_OFFICIALS,
        SQL
    }

    @Serializable
    data class ChatGroup(
        val id: String = "",
        val name: String = "",
        val members: List<String> = emptyList(),
        val type: GroupType = GroupType.MANUAL,
        val selectFields: String = "",
        val whereClause: String = ""
    )
}
