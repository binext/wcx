package com.Johnny.wcx.utils

import java.util.concurrent.ConcurrentHashMap

/**
 * 临时诊断日志（只在诊断包里使用，排查结束后整体删除）。
 *
 * release 包里 `WeLogger.d` 会被直接丢弃（`D && !DEBUG` 就 return），所以排查期需要把关键
 * 数值用 I 级落盘。风险是刷屏 —— 这里给每条日志一个 key，同一个 key 在 [minGapMs] 内只写
 * 一次，并且可以传一个"值指纹"，指纹变了就立刻再写一条（用于"数值变了才记"的场景）。
 */
object DiagLog {

    private val lastAt = ConcurrentHashMap<String, Long>()
    private val lastSig = ConcurrentHashMap<String, String>()

    fun once(
        key: String,
        minGapMs: Long = 3_000L,
        sig: String? = null,
        msg: () -> String,
    ) {
        val now = android.os.SystemClock.uptimeMillis()
        if (sig != null && lastSig[key] != sig) {
            lastSig[key] = sig
            lastAt[key] = now
            WeLogger.i("DIAG", "[$key] " + msg())
            return
        }
        val last = lastAt[key] ?: 0L
        if (now - last < minGapMs) return
        lastAt[key] = now
        WeLogger.i("DIAG", "[$key] " + msg())
    }
}
