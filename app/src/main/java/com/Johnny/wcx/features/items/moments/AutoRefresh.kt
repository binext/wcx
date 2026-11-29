package com.Johnny.wcx.features.items.moments

import androidx.activity.ComponentActivity
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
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
import com.Johnny.wcx.utils.DiagLog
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

    /**
     * 上一次真正刷新的时刻（毫秒，持久化）。
     *
     * 以前每次 onEnable 都从零重新 delay(interval)，而模块重载 / 停用启用 / 进程重启都会重跑 onEnable
     * —— 用户每测一次就把倒计时清零一次，看起来像"自动刷新没起作用"。改成按持久化时刻算剩余时间。
     */
    private var lastRefreshAt by WePrefs.prefOption("moments_auto_refresh_last_at", 0L)

    fun interface IRefreshListener {
        fun onRefresh()
    }

    private val refreshListeners = CopyOnWriteArrayList<IRefreshListener>()

    fun addListener(listener: IRefreshListener) {
        refreshListeners.add(listener)
    }

    fun removeListener(listener: IRefreshListener) {
        refreshListeners.remove(listener)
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
        // 诊断：把间隔和"下一次什么时候刷新"打出来，否则"没刷新"和"还没到时间"分不清
        val remaining = remainingMs(intervalMinutes.coerceAtLeast(1L)) / 60_000L
        DiagLog.once("ar.enable", 500L, "on:${intervalMinutes}|$remaining") {
            "enabled: interval=${intervalMinutes}min, next refresh in ${remaining}min " +
                "(lastRefreshAt=$lastRefreshAt)"
        }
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
                delay(remainingMs(interval))
                lastRefreshAt = System.currentTimeMillis()
                refreshMoments()
            }
        }
    }

    /** 距下一次刷新还有多久：以持久化的上次刷新时刻为基准，重载 / 重启都不重置倒计时。 */
    private fun remainingMs(intervalMin: Long): Long {
        val intervalMs = intervalMin * 60_000L
        val last = lastRefreshAt
        val now = System.currentTimeMillis()
        if (last <= 0L || last > now) return intervalMs
        val remaining = intervalMs - (now - last)
        // 如果重载时离上次刷新已超过一个间隔，说明这段时间被冻结吞掉了，最多等 1 分钟就补刷，
        // 但仍然保留 1 分钟下限，避免频繁重载导致连续刷朋友圈。
        return remaining.coerceIn(60_000L, intervalMs)
    }

    private fun refreshMoments() {
        // 诊断：这整条链路原来只有 D 级日志，release 下完全不可见，改成 I 级落盘
        DiagLog.once("ar.tick", 1_000L, "tick") { "refresh tick (interval=${intervalMinutes}min)" }
        try {
            methodDoFpList.method.invoke(
                snsLogicSnsServer,
                1, "@__weixintimtline", false, false, 0
            )
            DiagLog.once("ar.ok", 1_000L, "ok") {
                "doFpList invoked ok, notifying ${refreshListeners.size} listener(s)"
            }
            refreshListeners.forEach { it.onRefresh() }
        } catch (e: Exception) {
            DiagLog.once("ar.fail", 1_000L, e.javaClass.simpleName) {
                "refresh failed: ${e.javaClass.simpleName}: ${e.message}"
            }
            WeLogger.w(TAG, "exception during refreshing: ${e.message}")
        }
    }

    override fun onClick(context: ComponentActivity) {
        showComposeDialog(context) {
            var intervalInput by remember { mutableStateOf(intervalMinutes.toString()) }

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
                    }
                },
                confirmButton = {
                    Button(onClick = {
                        intervalMinutes = (intervalInput.toLongOrNull() ?: DEFAULT_INTERVAL_MINUTES).coerceAtLeast(1L)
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
