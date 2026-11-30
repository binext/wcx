package com.Johnny.wcx.features.items.moments

import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ListItem
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import dev.ujhhgtg.reflekt.reflekt
import com.Johnny.wcx.dexkit.abc.IResolveDex
import com.Johnny.wcx.dexkit.dsl.dexMethod
import com.Johnny.wcx.features.core.ClickableFeature
import com.Johnny.wcx.features.core.Feature
import com.Johnny.wcx.preferences.WePrefs
import com.Johnny.wcx.ui.content.AlertDialogContent
import com.Johnny.wcx.ui.content.Button
import com.Johnny.wcx.ui.content.DefaultColumn
import com.Johnny.wcx.ui.content.TextButton
import com.Johnny.wcx.ui.utils.showComposeDialog
import com.Johnny.wcx.utils.WeLogger
import com.Johnny.wcx.utils.android.showToast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.minutes

@Feature(name = "自动刷新", categories = ["朋友圈"], description = "定时自动刷新朋友圈列表")
object AutoRefresh : ClickableFeature(), IResolveDex {

    private const val TAG = "AutoRefresh"
    private const val DEFAULT_INTERVAL_MINUTES = 30L

    private var intervalMinutes by WePrefs.prefOption("moments_auto_refresh_interval_minutes", DEFAULT_INTERVAL_MINUTES)

    /** 仅在有候选时刷新：没有待处理动态就跳过本轮刷新（连续跳过 MAX_CONSECUTIVE_SKIPS 轮后强制刷一次兜底）。 */
    private var onlyWhenNeeded by WePrefs.prefOption("moments_auto_refresh_only_when_needed", true)

    private const val MAX_CONSECUTIVE_SKIPS = 5

    fun interface IRefreshListener {
        fun onRefresh()
    }

    /** 候选提供者：返回当前待处理候选数；返回负值表示不参与判断（如自动点赞关闭或处于"刷到即时"模式）。 */
    fun interface ICandidateProvider {
        fun pendingCandidateCount(): Int
    }

    private val refreshListeners = CopyOnWriteArrayList<IRefreshListener>()
    private val candidateProviders = CopyOnWriteArrayList<ICandidateProvider>()

    @Volatile
    private var consecutiveSkips = 0

    fun addListener(listener: IRefreshListener) {
        refreshListeners.add(listener)
    }

    fun removeListener(listener: IRefreshListener) {
        refreshListeners.remove(listener)
    }

    fun addCandidateProvider(provider: ICandidateProvider) {
        candidateProviders.add(provider)
    }

    fun removeCandidateProvider(provider: ICandidateProvider) {
        candidateProviders.remove(provider)
    }

    private var refreshJob: Job? = null
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val methodGetSnsCore by dexMethod {
        matcher {
            usingEqStrings("getCore", "com.tencent.mm.plugin.sns.model.SnsCore")
        }
    }

    private val methodDoFpList by dexMethod {
        matcher {
            usingEqStrings("doFpList", $$"com.tencent.mm.plugin.sns.model.SnsLogic$SnsServer")
        }
    }

    private val snsLogicSnsServer by lazy {
        val snsCore = methodGetSnsCore.method.invoke(null)
        snsCore.reflekt().firstField {
            type = methodDoFpList.method.declaringClass
        }.get()!!
    }

    override fun onEnable() {
        startRefreshingJob()
    }

    override fun onDisable() {
        refreshJob?.cancel()
        refreshJob = null
    }

    private fun startRefreshingJob() {
        refreshJob?.cancel()
        val interval = intervalMinutes.coerceAtLeast(1L)
        refreshJob = scope.launch {
            while (isActive) {
                delay(interval.minutes)
                refreshMoments()
            }
        }
    }

    private suspend fun refreshMoments() {
        try {
            // 「仅在有候选时刷新」：只在有参与者（全量模式自动点赞）时生效；
            // 自动点赞关闭或"刷到即时"模式下，刷新行为与原来完全一致。
            if (onlyWhenNeeded) {
                val counts = candidateProviders.map { runCatching { it.pendingCandidateCount() }.getOrDefault(-1) }
                    .filter { it >= 0 }
                if (counts.isNotEmpty()) {
                    val total = counts.sum()
                    if (total == 0 && consecutiveSkips < MAX_CONSECUTIVE_SKIPS) {
                        consecutiveSkips++
                        WeLogger.i(TAG, "ar.tick candidates=0 skip refresh (consecutive=$consecutiveSkips)")
                        return
                    }
                    WeLogger.i(
                        TAG,
                        if (total == 0) "ar.tick candidates=0 forced refresh after $consecutiveSkips skips"
                        else "ar.tick candidates=$total refresh"
                    )
                }
            }
            consecutiveSkips = 0
            WeLogger.d(TAG, "refreshing moments")
            methodDoFpList.method.invoke(
                snsLogicSnsServer,
                1, "@__weixintimtline", false, false, 0
            )
            // 稳定期：等时间线刷新的网络路径热起来再触发点赞扫描（参照 RT：先刷新、后点赞）。
            delay(2_000)
            refreshListeners.forEach { it.onRefresh() }
        } catch (e: Exception) {
            WeLogger.w(TAG, "exception during refreshing: ${e.message}")
        }
    }

    override fun onClick(context: ComponentActivity) {
        showComposeDialog(context) {
            var intervalInput by remember { mutableStateOf(intervalMinutes.toString()) }
            var onlyWhenNeededInput by remember { mutableStateOf(onlyWhenNeeded) }

            AlertDialogContent(
                title = { Text("自动刷新") },
                text = {
                    DefaultColumn(Modifier.verticalScroll(rememberScrollState())) {
                        TextField(
                            value = intervalInput,
                            onValueChange = { intervalInput = it.filter { c -> c.isDigit() }.take(4) },
                            label = { Text("刷新间隔 (分钟)") },
                            supportingText = { Text("每隔指定时间自动刷新一次朋友圈列表") },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                        )

                        ListItem(
                            modifier = Modifier.clickable { onlyWhenNeededInput = !onlyWhenNeededInput },
                            headlineContent = { Text("仅在有候选时刷新") },
                            supportingContent = { Text("没有待点赞的新动态就跳过本轮刷新，省流量；连续跳过 5 轮后仍会强制刷新一次。仅在自动点赞「后台自动处理」模式下生效") },
                            trailingContent = { Switch(checked = onlyWhenNeededInput, onCheckedChange = { onlyWhenNeededInput = it }) },
                        )
                    }
                },
                confirmButton = {
                    Button(onClick = {
                        intervalMinutes = (intervalInput.toLongOrNull() ?: DEFAULT_INTERVAL_MINUTES).coerceAtLeast(1L)
                        onlyWhenNeeded = onlyWhenNeededInput
                        consecutiveSkips = 0
                        if (isEnabled) startRefreshingJob()
                        showToast("已保存")
                        onDismiss()
                    }) { Text("确定") }
                },
                dismissButton = { TextButton(onDismiss) { Text("取消") } }
            )
        }
    }
}
