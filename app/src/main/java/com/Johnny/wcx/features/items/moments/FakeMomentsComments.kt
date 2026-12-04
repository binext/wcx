package com.Johnny.wcx.features.items.moments

import android.content.ContentValues
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.Johnny.wcx.features.api.core.WeDatabaseApi
import com.Johnny.wcx.features.api.core.WeDatabaseListenerApi
import com.Johnny.wcx.features.api.core.models.IWeContact
import com.Johnny.wcx.features.api.ui.WeMomentsApi
import com.Johnny.wcx.features.api.ui.WeMomentsContextMenuApi
import com.Johnny.wcx.features.core.ClickableFeature
import com.Johnny.wcx.features.core.Feature
import com.Johnny.wcx.preferences.WePrefs
import com.Johnny.wcx.ui.content.AlertDialogContent
import com.Johnny.wcx.ui.content.Button
import com.Johnny.wcx.ui.content.ContactsSelector
import com.Johnny.wcx.ui.content.DefaultColumn
import com.Johnny.wcx.ui.content.TextButton
import com.Johnny.wcx.ui.utils.EditIcon
import com.Johnny.wcx.ui.utils.showComposeDialog
import com.Johnny.wcx.utils.WeLogger
import com.Johnny.wcx.utils.android.runOnUiThread
import com.Johnny.wcx.utils.android.showToast
import com.Johnny.wcx.utils.android.showToastSuspend
import com.Johnny.wcx.utils.reflection.BString
import com.tencent.mm.plugin.sns.ui.SnsCommentFooter
import com.tencent.mm.protocal.protobuf.SnsObject
import dev.ujhhgtg.reflekt.reflekt
import dev.ujhhgtg.reflekt.utils.createInstance
import dev.ujhhgtg.reflekt.utils.makeAccessible
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.LinkedList
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/**
 * 伪评论：朋友圈长按菜单 →「伪评论」→ 选择方式（指定联系人 / 随机数量）→ 输入内容 → 好友出现在这条朋友圈的评论区。
 *
 * 评论实际保存在这条朋友圈自己的 `SnsInfo.attrBuf`：
 * `SnsObject.CommentUserList`。这里不是 `SnsComment` 表——后者是 SNS 通知记录，
 * 真机表结构也只有 snsID / talker / curActionBuf 等列，并不保存信息流评论正文。
 *
 * 与「伪点赞」共用已验证的 `WeMomentsApi.rewriteSnsInfoAttrBuf` 写回链路，仅本机显示。
 */
@Feature(name = "伪评论", categories = ["朋友圈"], description = "让选中的好友以指定内容出现在这条朋友圈的评论区（仅本机显示）")
object FakeMomentsComments : ClickableFeature(), WeMomentsContextMenuApi.IMenuItemsProvider,
    WeDatabaseListenerApi.IUpdateListener {

    private const val TAG = "FakeMomentsComments"
    private const val MENU_ID = 777021
    private const val PREF_KEY = "fake_moments_comments"
    private const val TEMPLATE_KEY = "fake_moments_comment_templates"
    private const val ASSIGN_MODE_KEY = "fake_moments_comment_assign_mode"
    private const val MODE_ROTATE = "rotate"
    private const val MODE_RANDOM = "random"

    /** 探测出来的评论时间字段名（8.0.80 = "i"）。同版本字段名不变，存下来就不用每次猜。 */
    private const val TIME_FIELD_KEY = "fake_moments_comment_time_field"

    /** 微信朋友圈评论正文的实际长度上限很宽松，这里收紧到 60 字，避免导入长段落。 */
    private const val MAX_TEMPLATE_LENGTH = 60

    /** createTime 是评论时间（秒），0 表示还没定；真正写 attrBuf 时才按动态发布时间封底算出来。 */
    private class Inserted(
        val wxId: String,
        val content: String,
        val commentId: Long,
        var createTime: Int = 0,
    )

    /** snsId -> 本机注入的伪评论，供清除和微信刷新动态后重新注入。 */
    private val inserted = ConcurrentHashMap<Long, MutableList<Inserted>>()

    private lateinit var entryClass: Class<*>
    private lateinit var usernameField: Field
    private lateinit var nicknameField: Field
    private lateinit var contentField: Field
    private lateinit var replyUsernameField: Field
    private lateinit var parseFromMethod: Method

    /** 评论条目的时间字段（秒）；字段名混淆，先按名字找，找不到再用真实评论的值探测。 */
    private var timeField: Field? = null

    /** 这条朋友圈的发布时间字段（SnsObject.CreateTime），用作评论时间下限。 */
    private var snsTimeField: Field? = null

    /** 设置页点击「伪评论」：配置评论模板与分配方式。 */
    override fun onClick(context: ComponentActivity) {
        showComposeDialog(context) {
            var templates by remember { mutableStateOf(loadTemplates()) }
            var selected by remember { mutableStateOf(emptySet<String>()) }
            var randomMode by remember { mutableStateOf(loadAssignMode() == MODE_RANDOM) }
            var draft by remember { mutableStateOf("") }
            var showImport by remember { mutableStateOf(false) }
            var importText by remember { mutableStateOf("") }

            AlertDialogContent(
                title = { Text("伪评论模板") },
                text = {
                    DefaultColumn(modifier = Modifier.fillMaxWidth(), scrollable = true) {
                        Text(
                            "评论时可从模板勾选多条，按下面选的方式分给不同好友；一条都不勾就用评论对话框里手输的那条。",
                            style = MaterialTheme.typography.bodySmall,
                        )

                        ListItem(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { randomMode = !randomMode },
                            headlineContent = { Text("随机分配") },
                            supportingContent = {
                                Text(
                                    if (randomMode) "每位好友各自随机取一条，同批可能重复"
                                    else "轮转分配：洗牌后依次发给不同好友，同批不重复"
                                )
                            },
                            trailingContent = { Switch(checked = randomMode, onCheckedChange = null) },
                        )

                        HorizontalDivider()

                        if (templates.isEmpty()) {
                            Text("还没有模板，可在下面新增或批量导入", style = MaterialTheme.typography.bodySmall)
                        } else {
                            Text(
                                "共 ${templates.size} 条，勾选后可批量删除",
                                style = MaterialTheme.typography.labelSmall,
                            )
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                templates.forEach { item ->
                                    CompactTemplateRow(
                                        text = item,
                                        checked = item in selected,
                                        onToggle = {
                                            selected = if (item in selected) selected - item else selected + item
                                        },
                                    )
                                }
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                TextButton(onClick = {
                                    selected =
                                        if (selected.size == templates.size) emptySet() else templates.toSet()
                                }) {
                                    Text(if (selected.size == templates.size) "取消全选" else "全选")
                                }
                                TextButton(
                                    enabled = selected.isNotEmpty(),
                                    onClick = {
                                        templates = templates.filterNot { it in selected }
                                        selected = emptySet()
                                    },
                                ) { Text("删除选中（${selected.size}）") }
                            }
                        }

                        Row(verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                value = draft,
                                onValueChange = { draft = it },
                                placeholder = { Text("新增一条评论语") },
                                singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            Button(onClick = {
                                val text = draft.trim()
                                if (text.isEmpty()) {
                                    showToast("请输入内容")
                                    return@Button
                                }
                                if (text.length > MAX_TEMPLATE_LENGTH) {
                                    showToast("单条最多 $MAX_TEMPLATE_LENGTH 字")
                                    return@Button
                                }
                                if (text !in templates) templates = templates + text
                                draft = ""
                            }) { Text("添加") }
                        }

                        if (showImport) {
                            OutlinedTextField(
                                value = importText,
                                onValueChange = { importText = it },
                                placeholder = { Text("一行一条，粘贴后点导入") },
                                minLines = 5,
                                maxLines = 8,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Button(onClick = {
                                    val parsed = parseImport(importText)
                                    if (parsed.isEmpty()) {
                                        showToast("没有可导入的内容")
                                        return@Button
                                    }
                                    templates = (templates + parsed).distinct()
                                    showToast("已导入，共 ${templates.size} 条")
                                    importText = ""
                                    showImport = false
                                }) { Text("导入") }
                                TextButton(onClick = {
                                    showImport = false
                                    importText = ""
                                }) { Text("收起") }
                            }
                        } else {
                            Button(
                                onClick = { showImport = true },
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text("批量导入") }
                        }
                    }
                },
                confirmButton = {
                    Button(onClick = {
                        saveTemplates(templates)
                        saveAssignMode(if (randomMode) MODE_RANDOM else MODE_ROTATE)
                        onDismiss()
                        showToast("已保存 ${templates.size} 条模板")
                    }) { Text("保存") }
                },
                dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
            )
        }
    }

    override fun onEnable() {
        val resolved = runCatching {
            entryClass = SnsCommentFooter::class.java.getMethod("getCommentInfo").returnType
            // 与「伪点赞」「隐藏联系人朋友圈」一致：Username、Nickname、Content、ReplyUsername。
            val strings = entryClass.reflekt().fields { type = BString }.map { it.self.makeAccessible() }
            require(strings.size >= 4) { "SNS comment entry has ${strings.size} string fields" }
            usernameField = strings[0]
            nicknameField = strings[1]
            contentField = strings[2]
            replyUsernameField = strings[3]
            parseFromMethod = SnsObject::class.reflekt().firstMethod { name = "parseFrom"; superclass() }.self
            // 评论时间：8.0.80 里条目字段名全混淆（d/e/f/g… 没有 time 字样），先按名字试一次，
            // 失手后在写入时用「真实评论的字段值」探测（落在秒级时间戳区间的那个 int/long 就是它）。
            val entryFields = entryClass.declaredFields
            timeField = entryFields.firstOrNull {
                (it.type == Int::class.javaPrimitiveType || it.type == Long::class.javaPrimitiveType) &&
                    it.name.contains("time", ignoreCase = true)
            }?.apply { makeAccessible() }
            // 动态发布时间（protobuf 字段名未混淆），用来给评论时间封底。
            snsTimeField = SnsObject::class.java.declaredFields.firstOrNull {
                (it.type == Int::class.javaPrimitiveType || it.type == Long::class.javaPrimitiveType) &&
                    it.name.contains("time", ignoreCase = true)
            }?.apply { makeAccessible() }
            true
        }.getOrElse {
            WeLogger.e(TAG, "解析朋友圈评论结构失败", it)
            return
        }
        if (!resolved) return
        loadConfig()
        WeMomentsContextMenuApi.addProvider(this)
        WeDatabaseListenerApi.addListener(this)
    }

    override fun onDisable() {
        WeMomentsContextMenuApi.removeProvider(this)
        WeDatabaseListenerApi.removeListener(this)
    }

    /** 微信从服务器刷新这条动态时会重写 attrBuf，在写库前把本机伪评论补回去。 */
    override fun onUpdate(
        table: String,
        values: ContentValues,
        whereClause: String?,
        whereArgs: Array<String>?,
        conflictAlgorithm: Int,
    ) {
        if (table != "SnsInfo") return
        runCatching {
            val snsId = (values.get("snsId") as? Number)?.toLong() ?: return@runCatching
            val comments = inserted[snsId].orEmpty()
            if (comments.isEmpty()) return@runCatching
            val raw = values.get("attrBuf") as? ByteArray ?: return@runCatching
            values.put("attrBuf", rebuildAttrBuf(raw, comments, comments) ?: return@runCatching)
        }.onFailure { WeLogger.e(TAG, "重新注入伪评论失败", it) }
    }

    override fun getMenuItems() = listOf(
        WeMomentsContextMenuApi.MenuItem(MENU_ID, "伪评论", EditIcon, { _, _ -> true }) { moment ->
            val snsInfo = moment.snsInfo ?: return@MenuItem
            val snsId = runCatching {
                (snsInfo.reflekt().getField("field_snsId", true) as Number).toLong()
            }.getOrNull()
            if (snsId == null) {
                showToast("拿不到这条朋友圈的 ID")
                return@MenuItem
            }
            val activity = moment.activity

            // 选人来源只取真实好友：群、公众号、服务号、系统号一律不进候选。
            fun realContacts(): List<IWeContact> = runCatching {
                WeDatabaseApi.getFriends()
            }.getOrDefault(emptyList())

            fun showSelector(initialSelected: Set<String>) {
                showComposeDialog(activity) {
                    ContactsSelector(
                        title = "选择要评论的好友",
                        contacts = realContacts(),
                        initialSelectedWxIds = initialSelected,
                        onDismiss = onDismiss,
                        onConfirm = { selected ->
                            onDismiss()
                            if (selected.isEmpty()) return@ContactsSelector
                            showComposeDialog(activity) {
                                CommentContentDialog(
                                    snsId = snsId,
                                    selected = selected,
                                    onDismiss = { onDismiss() },
                                )
                            }
                        },
                    )
                }
            }

            /** 与「伪点赞」同款方式弹窗：选指定联系人 / 填随机数量。 */
            fun showModeDialog() {
                val existingWxIds = inserted[snsId].orEmpty().map { it.wxId }.toSet()
                showComposeDialog(activity) {
                    var countInput by remember { mutableStateOf("") }
                    AlertDialogContent(
                        title = { Text("伪评论方式") },
                        text = {
                            DefaultColumn {
                                Button(
                                    onClick = {
                                        onDismiss()
                                        showSelector(existingWxIds)
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                ) { Text("选择指定联系人") }

                                HorizontalDivider()

                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    OutlinedTextField(
                                        value = countInput,
                                        onValueChange = { countInput = it.filter(Char::isDigit) },
                                        label = { Text("随机数量") },
                                        singleLine = true,
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                        modifier = Modifier.weight(1f),
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Button(onClick = {
                                        val count = countInput.toIntOrNull() ?: 0
                                        if (count <= 0) {
                                            showToast("请输入随机数量")
                                            return@Button
                                        }
                                        // 随机池排除已经有过伪评论的人，避免同一人出现两条。
                                        val pool = realContacts().filter { it.wxId !in existingWxIds }
                                        if (pool.isEmpty()) {
                                            showToast("没有可用的随机联系人")
                                            return@Button
                                        }
                                        val picked = pool.shuffled().take(count).map { it.wxId }.toSet()
                                        WeLogger.i(
                                            TAG,
                                            "伪评论随机选人：请求 $count 人，池 ${pool.size} 人，实际 ${picked.size} 人",
                                        )
                                        onDismiss()
                                        showComposeDialog(activity) {
                                            CommentContentDialog(
                                                snsId = snsId,
                                                selected = picked,
                                                onDismiss = { onDismiss() },
                                            )
                                        }
                                    }) { Text("确定") }
                                }
                            }
                        },
                        confirmButton = {
                            TextButton(onClick = onDismiss) { Text("取消") }
                        },
                        dismissButton = {
                            TextButton(onClick = {
                                onDismiss()
                                clearFakeComments(snsId)
                            }) { Text("清除") }
                        },
                    )
                }
            }

            val existing = inserted[snsId].orEmpty()
            if (existing.isEmpty()) {
                showModeDialog()
                return@MenuItem
            }

            // 已有伪评论时先给出一键清空入口；不清空则继续进入方式选择。
            showComposeDialog(activity) {
                AlertDialogContent(
                    title = { Text("伪评论") },
                    text = { Text("本条已有 ${existing.size} 条伪评论，是否清空？") },
                    confirmButton = {
                        Button(onClick = {
                            onDismiss()
                            showModeDialog()
                        }) { Text("继续伪评论") }
                    },
                    dismissButton = {
                        TextButton(onClick = {
                            onDismiss()
                            clearFakeComments(snsId)
                        }) { Text("一键清空") }
                    },
                )
            }
        },
    )

    /**
     * 限高可滚动列表，右侧常显一条细滚动条（长度按内容比例、位置跟着滚动走），
     * 让“这里能上下滑”一眼可见。Android Compose 没有 VerticalScrollbar，只能这样自绘。
     */
    @Composable
    private fun ScrollableList(
        maxHeight: Dp,
        content: @Composable ColumnScope.() -> Unit,
    ) {
        val scroll = rememberScrollState()
        var viewport by remember { mutableStateOf(0) }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = maxHeight),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .onSizeChanged { viewport = it.height }
                    .verticalScroll(scroll),
                verticalArrangement = Arrangement.spacedBy(2.dp),
                content = content,
            )
            val maxScroll = scroll.maxValue
            if (maxScroll > 0 && viewport > 0) {
                val density = LocalDensity.current
                val thumbPx = (viewport.toFloat() * viewport / (viewport + maxScroll)).coerceAtLeast(28f)
                val offsetPx = (viewport - thumbPx) * (scroll.value.toFloat() / maxScroll)
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .width(3.dp)
                        .height(with(density) { thumbPx.toDp() })
                        .offset(y = with(density) { offsetPx.toDp() })
                        .background(
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.28f),
                            shape = RoundedCornerShape(2.dp),
                        ),
                )
            }
        }
    }

    /** 紧凑模板行：整行点击切换，替代 material3 ListItem 的 56dp 最小行高。 */
    @Composable
    private fun CompactTemplateRow(text: String, checked: Boolean, onToggle: () -> Unit) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 38.dp)
                .clickable(onClick = onToggle),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Checkbox(
                checked = checked,
                onCheckedChange = null,
                modifier = Modifier.size(20.dp),
            )
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 4.dp),
            )
        }
    }

    @Composable
    private fun CommentContentDialog(snsId: Long, selected: Set<String>, onDismiss: () -> Unit) {
        var input by remember { mutableStateOf("") }
        var picked by remember { mutableStateOf(emptySet<Int>()) }
        val templates = remember { loadTemplates() }
        val existing = inserted[snsId].orEmpty()
        AlertDialogContent(
            title = { Text("评论内容") },
            text = {
                DefaultColumn(modifier = Modifier.fillMaxWidth(), scrollable = true) {
                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it },
                        placeholder = { Text("例如 666（不勾模板时用这条）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (templates.isNotEmpty()) {
                        HorizontalDivider()
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "从模板选（已选 ${picked.size}/${templates.size}）",
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = {
                                picked =
                                    if (picked.size == templates.size) emptySet()
                                    else templates.indices.toSet()
                            }) {
                                Text(if (picked.size == templates.size) "取消全选" else "全选")
                            }
                        }
                        ScrollableList(maxHeight = 200.dp) {
                            templates.forEachIndexed { index, item ->
                                CompactTemplateRow(
                                    text = item,
                                    checked = index in picked,
                                    onToggle = {
                                        picked = if (index in picked) picked - index else picked + index
                                    },
                                )
                            }
                        }
                        Text("列表可上下滑动", style = MaterialTheme.typography.labelSmall)
                    }
                    if (existing.isNotEmpty()) {
                        TextButton(onClick = {
                            onDismiss()
                            clearFakeComments(snsId)
                        }) { Text("清除本条伪评论（${existing.size}）") }
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    val manual = input.trim()
                    val contents = when {
                        picked.isNotEmpty() -> picked.sorted().map { templates[it] }
                        manual.isNotEmpty() -> listOf(manual)
                        else -> {
                            showToast("请输入评论内容或勾选模板")
                            return@Button
                        }
                    }
                    onDismiss()
                    insertFakeComments(snsId, selected, contents)
                }) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        )
    }

    private fun insertFakeComments(snsId: Long, wxIds: Set<String>, contents: List<String>) {
        CoroutineScope(Dispatchers.IO).launch {
            val previous = inserted[snsId].orEmpty()
            var localId = System.currentTimeMillis()
            val additions = assignContents(wxIds, contents).map { item ->
                Inserted(item.first, item.second, localId++)
            }
            val updated = previous + additions
            val applied = WeMomentsApi.rewriteSnsInfoAttrBuf(snsId) { obj ->
                rebuildComments(obj, previous + additions, updated)
            }
            if (!applied) {
                showToastSuspend("伪评论写入失败，请查看日志")
                return@launch
            }
            inserted[snsId] = updated.toMutableList()
            saveConfig()
            runOnUiThread { refreshMomentsLists() }
            WeLogger.i(TAG, "已写入 ${additions.size} 条伪评论：snsId=$snsId")
            showToastSuspend("已为 ${additions.size} 位好友写入伪评论")
        }
    }

    /** 一人一条：单条内容所有好友共用；多条按设置里的方式分给不同好友。 */
    private fun assignContents(wxIds: Set<String>, contents: List<String>): List<Pair<String, String>> {
        val users = wxIds.toList()
        val pool = contents.map { it.trim() }.filter { it.isNotEmpty() }
        if (users.isEmpty() || pool.isEmpty()) return emptyList()
        if (pool.size == 1) return users.map { it to pool[0] }
        return if (loadAssignMode() == MODE_RANDOM) {
            users.map { it to pool[Random.nextInt(pool.size)] }
        } else {
            // 轮转：先洗牌再按序发，保证同批内相邻不重复、选中的每条模板都用上。
            val shuffled = pool.shuffled()
            users.mapIndexed { index, wxId -> wxId to shuffled[index % shuffled.size] }
        }
    }

    /**
     * 给这批评论撒时间：在「动态发布之后 ~ 现在前 30 秒」里随机取点并排序，
     * 正常动态最多回溯 6 小时，避免几条评论跨好几天。
     * 间隔因此长短不一（不是固定 120 秒），并且严格不早于发布时间。
     */
    private fun resolveCreateTimes(additions: List<Inserted>, snsCreateTime: Long): List<Int> {
        val result = IntArray(additions.size)
        val pending = additions.count { it.createTime == 0 }
        if (pending == 0) return result.toList()

        val now = System.currentTimeMillis() / 1000
        val end = now - 30
        // 动态发布时间可信（1e9 秒以上且早于现在）时，评论不早于发布后 1 分钟。
        val floor = if (snsCreateTime in 1_000_000_000L until now) snsCreateTime + 60 else 0L
        val lower = maxOf(floor, end - 6 * 3600L)
        val span = end - lower

        val times: LongArray = if (span >= pending * 45L) {
            LongArray(pending) { Random.nextLong(lower, end + 1) }.sortedArray()
        } else {
            // 动态刚发 / 区间太窄：从下限起按最小 3 秒等分，再叠半段随机抖动，保证递增且不越界。
            val gap = maxOf(3L, span / pending)
            LongArray(pending) { index ->
                (lower + index * gap + Random.nextLong(0, maxOf(1L, gap / 2))).coerceAtMost(end)
            }
        }

        var seq = 0
        additions.forEachIndexed { index, item ->
            if (item.createTime != 0) return@forEachIndexed
            result[index] = times[seq++].toInt()
        }
        WeLogger.i(
            TAG,
            "本批评论时间：动态 CreateTime=$snsCreateTime，${times.first()}~${times.last()}（$pending 条）",
        )
        return result.toList()
    }

    private fun clearFakeComments(snsId: Long) {
        val previous = inserted[snsId].orEmpty()
        if (previous.isEmpty()) return
        CoroutineScope(Dispatchers.IO).launch {
            val applied = WeMomentsApi.rewriteSnsInfoAttrBuf(snsId) { obj ->
                rebuildComments(obj, previous, emptyList())
            }
            if (!applied) {
                showToastSuspend("伪评论清除失败，请查看日志")
                return@launch
            }
            inserted.remove(snsId)
            saveConfig()
            runOnUiThread { refreshMomentsLists() }
            showToastSuspend("已清除 ${previous.size} 条伪评论")
        }
    }

    /**
     * 保留真实评论，先移除本轮管理的旧伪评论，再追加带用户名、昵称和正文的新伪评论。
     * 评论列表和两处计数必须一起更新，否则详情页和信息流可能显示不一致。
     */
    private fun rebuildAttrBuf(raw: ByteArray, remove: List<Inserted>, additions: List<Inserted>): ByteArray? =
        runCatching {
            val snsObj = SnsObject()
            parseFromMethod.invoke(snsObj, raw)
            rebuildComments(snsObj, remove, additions)
            snsObj.toByteArray()
        }.onFailure { WeLogger.e(TAG, "重建朋友圈评论列表失败", it) }.getOrNull()

    /** 直接在解析好的 SnsObject 上增删评论：点击写入走 rewriteSnsInfoAttrBuf，拿到的就是对象。 */
    private fun rebuildComments(snsObj: SnsObject, remove: List<Inserted>, additions: List<Inserted>) {
        ensureTimeField(snsObj)
        val snsCreateTime = snsCreateTimeOf(snsObj)
        val times = resolveCreateTimes(additions, snsCreateTime)
        val removeKeys = remove.mapTo(HashSet()) { it.wxId to it.content }
        val merged = LinkedList<Any>()
        (snsObj.CommentUserList as? List<*>).orEmpty().filterNotNull().forEach { entry ->
            val username = usernameField.get(entry) as? String
            val content = contentField.get(entry) as? String
            if ((username to content) in removeKeys) return@forEach
            merged.add(entry)
        }
        additions.forEachIndexed { index, item ->
            val entry = entryClass.createInstance()
            usernameField.set(entry, item.wxId)
            nicknameField.set(entry, displayNameOf(item.wxId))
            contentField.set(entry, item.content)
            replyUsernameField.set(entry, "")
            if (item.createTime == 0) item.createTime = times[index]
            setCreateTime(entry, item.createTime)
            merged.add(entry)
        }
        snsObj.CommentUserList = merged
        snsObj.CommentUserListCount = merged.size
        snsObj.CommentCount = merged.size
    }

    /**
     * 改库后朋友圈列表不会自己刷新（微信只在收到服务端回包时重建列表）。
     * 这里遍历所有存活 Activity，对朋友圈相关页调一次 notifyDataSetChanged。
     */
    private fun refreshMomentsLists() {
        runCatching {
            val atCls = Class.forName("android.app.ActivityThread")
            val current = atCls.getMethod("currentActivityThread").invoke(null) ?: return
            val field = atCls.getDeclaredField("mActivities").apply { isAccessible = true }
            val map = field.get(current) as? Map<*, *> ?: return
            map.values.forEach { record ->
                val activity = runCatching {
                    record!!.javaClass.getField("activity").get(record) as? android.app.Activity
                }.getOrNull() ?: return@forEach
                if (!activity.javaClass.name.startsWith("com.tencent.mm.plugin.sns")) return@forEach
                invokeNoArg(activity, "notifyDataSetChanged")
                refreshRecyclerIn(activity.window?.decorView)
            }
        }.onFailure { WeLogger.w(TAG, "refreshMomentsLists failed: ${it.message}") }
    }

    private fun refreshRecyclerIn(view: android.view.View?) {
        if (view == null) return
        if (view is androidx.recyclerview.widget.RecyclerView) {
            runCatching { view.adapter?.notifyDataSetChanged() }
            return
        }
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) refreshRecyclerIn(view.getChildAt(i))
        }
    }

    private fun invokeNoArg(target: Any, name: String) {
        val m: Method = runCatching { target.javaClass.getMethod(name) }.getOrNull() ?: return
        runCatching { m.invoke(target) }
    }

    /**
     * 8.0.80 的评论条目字段名被混淆成 d/e/f/g…，按名字找不到时间。
     * 首次按值探测一次（拿真实评论的 int/long 值落在秒级时间戳区间的那个），
     * 结果按字段名存进 prefs，之后同版本直接复用，不再每次猜。
     */
    private fun ensureTimeField(snsObj: SnsObject) {
        if (timeField != null) return
        rememberedTimeField()?.let {
            timeField = it
            return
        }
        val local = sampleCommentOf(snsObj)
        val sample = local ?: sampleCommentFromOtherMoments() ?: return
        val fields = sample.javaClass.declaredFields.filter {
            it.type == Int::class.javaPrimitiveType || it.type == Long::class.javaPrimitiveType
        }.onEach { runCatching { it.makeAccessible() } }
        val values = fields.associate { it.name to runCatching { it.get(sample) }.getOrNull() }
        timeField = fields.firstOrNull { f ->
            val v = (values[f.name] as? Number)?.toLong() ?: return@firstOrNull false
            val sec = if (v > 10_000_000_000L) v / 1000 else v
            sec in 1_500_000_000L..1_900_000_000L
        }?.apply { runCatching { makeAccessible() } }
        WeLogger.i(TAG, "按值探测时间字段=${timeField?.name ?: "<未找到>"}")
        timeField?.let { WePrefs.putString(TIME_FIELD_KEY, it.name) }
    }

    /** 上次探测成功的时间字段名：同版本字段名稳定，直接按名字取回，避免每次重新猜。 */
    private fun rememberedTimeField(): Field? {
        val name = WePrefs.getString(TIME_FIELD_KEY)?.takeIf { it.isNotBlank() } ?: return null
        val field = entryClass.declaredFields.firstOrNull { it.name == name } ?: return null
        if (field.type != Int::class.javaPrimitiveType && field.type != Long::class.javaPrimitiveType) return null
        return runCatching { field.apply { makeAccessible() } }.getOrNull()
    }

    /** 从一条动态的评论列表里挑真实评论：跳过数值全为 0 的（那多半是我们自己注入的伪评论）。 */
    private fun sampleCommentOf(snsObj: SnsObject): Any? =
        (snsObj.CommentUserList as? List<*>)
            ?.firstOrNull { it != null && hasNonZeroNumber(it) }

    /**
     * 本条没有真实评论时，从最近的动态里借一条真实评论做样本。
     * 只用 getSnsInfoBySnsId + parseFrom 读，不写回库。
     */
    private fun sampleCommentFromOtherMoments(): Any? = runCatching {
        if (!WeMomentsApi.isSnsDbAvailable()) return@runCatching null
        val rows = WeMomentsApi.querySnsDb(
            "SELECT snsId FROM SnsInfo WHERE snsId != 0 ORDER BY createTime DESC LIMIT 30",
        )
        for (row in rows) {
            val id = (row["snsId"] as? Number)?.toLong() ?: continue
            val info = WeMomentsApi.getSnsInfoBySnsId(id) ?: continue
            val raw = attrBufOf(info) ?: continue
            val obj = runCatching { SnsObject().also { parseFromMethod.invoke(it, raw) } }.getOrNull() ?: continue
            sampleCommentOf(obj)?.let { return@runCatching it }
        }
        null
    }.getOrNull()

    private fun hasNonZeroNumber(entry: Any): Boolean = entry.javaClass.declaredFields.any { f ->
        (f.type == Int::class.javaPrimitiveType || f.type == Long::class.javaPrimitiveType) &&
            runCatching {
                f.isAccessible = true
                ((f.get(entry) as? Number)?.toLong() ?: 0L) != 0L
            }.getOrDefault(false)
    }

    /** 在 SnsInfo 上取 attrBuf：字段名含 attr 的优先，否则取最大的 byte[] 字段。 */
    private fun attrBufOf(snsInfo: Any): ByteArray? = runCatching {
        val fields = generateSequence<Class<*>>(snsInfo.javaClass) { it.superclass }
            .takeWhile { it != Any::class.java }
            .flatMap { it.declaredFields.asSequence() }
            .filter { it.type == ByteArray::class.java }
            .onEach { it.isAccessible = true }
            .toList()
        (fields.firstOrNull { it.name.contains("attr", ignoreCase = true) }
            ?: fields.maxByOrNull { runCatching { (it.get(snsInfo) as? ByteArray)?.size ?: 0 }.getOrDefault(0) })
            ?.get(snsInfo) as? ByteArray
    }.getOrNull()

    /** 取这条朋友圈的发布时间（秒）：先读字段，读不到再走 protobuf 的 getCreateTime()。 */
    private fun snsCreateTimeOf(snsObj: SnsObject): Long {
        val byField = snsTimeField?.let { f ->
            runCatching { (f.get(snsObj) as? Number)?.toLong() }.getOrNull()
        }
        if (byField != null && byField > 0) return byField
        return runCatching {
            (SnsObject::class.java.getMethod("getCreateTime").invoke(snsObj) as? Number)?.toLong()
        }.getOrNull() ?: 0L
    }

    private fun setCreateTime(entry: Any, seconds: Int) {
        if (seconds <= 0) return
        val field = timeField ?: return
        runCatching {
            when (field.type) {
                Int::class.javaPrimitiveType -> field.set(entry, seconds)
                Long::class.javaPrimitiveType -> field.set(entry, seconds.toLong())
            }
        }.onFailure { WeLogger.w(TAG, "设置评论时间失败: ${it.message}") }
    }

    private fun displayNameOf(wxId: String): String =
        runCatching { WeDatabaseApi.getDisplayName(wxId) }
            .getOrNull()?.takeIf { it.isNotBlank() } ?: wxId

    private fun loadConfig() {
        val raw = runCatching { WePrefs.getString(PREF_KEY) }.getOrNull() ?: return
        runCatching {
            val root = JSONObject(raw)
            for (key in root.keys()) {
                val snsId = key.toLongOrNull() ?: continue
                val array = root.getJSONArray(key)
                val list = mutableListOf<Inserted>()
                for (i in 0 until array.length()) {
                    val o = array.getJSONObject(i)
                    list += Inserted(
                        o.getString("wxId"),
                        o.getString("content"),
                        o.optLong("commentId"),
                        o.optInt("createTime"),
                    )
                }
                inserted[snsId] = list
            }
        }.onFailure { WeLogger.e(TAG, "读取伪评论配置失败", it) }
    }

    private fun saveConfig() {
        runCatching {
            val root = JSONObject()
            for ((snsId, list) in inserted) {
                if (list.isEmpty()) continue
                val array = JSONArray()
                for (item in list) {
                    array.put(
                        JSONObject()
                            .put("wxId", item.wxId)
                            .put("content", item.content)
                            .put("commentId", item.commentId)
                            .put("createTime", item.createTime)
                    )
                }
                root.put(snsId.toString(), array)
            }
            WePrefs.putString(PREF_KEY, root.toString())
        }.onFailure { WeLogger.e(TAG, "保存伪评论配置失败", it) }
    }

    private fun loadTemplates(): List<String> = runCatching {
        val array = JSONArray(WePrefs.getStringOrDef(TEMPLATE_KEY, "[]"))
        buildList {
            for (i in 0 until array.length()) {
                val item = array.optString(i).trim()
                if (item.isNotEmpty() && item !in this) add(item)
            }
        }
    }.onFailure { WeLogger.e(TAG, "读取伪评论模板失败", it) }.getOrDefault(emptyList())

    private fun saveTemplates(list: List<String>) {
        runCatching {
            val array = JSONArray()
            list.distinct().forEach { array.put(it) }
            WePrefs.putString(TEMPLATE_KEY, array.toString())
        }.onFailure { WeLogger.e(TAG, "保存伪评论模板失败", it) }
    }

    private fun loadAssignMode(): String = runCatching {
        WePrefs.getStringOrDef(ASSIGN_MODE_KEY, MODE_ROTATE)
    }.getOrDefault(MODE_ROTATE)

    private fun saveAssignMode(mode: String) {
        runCatching { WePrefs.putString(ASSIGN_MODE_KEY, mode) }
            .onFailure { WeLogger.e(TAG, "保存评论分配方式失败", it) }
    }

    /** 批量导入：一行一条，去空行、去重，超长处截断。 */
    private fun parseImport(raw: String): List<String> =
        raw.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { if (it.length > MAX_TEMPLATE_LENGTH) it.take(MAX_TEMPLATE_LENGTH) else it }
            .distinct()
            .toList()
}
