package com.Johnny.wcx.features.items.moments

import android.content.res.Configuration
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.widget.TextView
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import h.Hchat.utils.KavaReflector
import com.Johnny.wcx.utils.WeLogger
import com.Johnny.wcx.utils.reflection.ClassLoaders

/**
 * 朋友圈胶囊注入。
 *
 * 两条链路：
 * 1. `BaseTimeLineItem` 的行绑定方法拿到当前行对应的 `SnsInfo`，把 snsId 记进线程上下文；
 * 2. 该行随后的文本设置若命中被拦记录，就在文本末尾追加胶囊。
 *
 * 绑定与文本设置多数发生在同一线程的同一调用栈上，用线程上下文传递；
 * 少数路径会延后到下一次消息循环，因此上下文带 1 秒有效期，超时即失效，避免标到别人头上。
 */
object MomentsBadgeInjector {

    private const val TAG = "MomentsBadgeInjector"
    private const val BASE_ITEM_CLASS = "com.tencent.mm.plugin.sns.ui.item.BaseTimeLineItem"
    private const val SNS_INFO_CLASS = "com.tencent.mm.plugin.sns.storage.SnsInfo"
    private const val SNS_UI_PACKAGE = "com.tencent.mm.plugin.sns.ui"
    private const val BADGE_TEXT = "已拦截"
    private const val CONTEXT_TTL_MS = 1000L

    private class RowContext(val snsId: Long, val at: Long)

    private val rowContext = ThreadLocal<RowContext>()
    private val logged = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    private fun logOnce(key: String, message: String) {
        if (logged.add(key)) WeLogger.i(TAG, message)
    }

    fun install(): Boolean {
        val baseItem = runCatching { ClassLoaders.HYBRID.loadClass(BASE_ITEM_CLASS) }.getOrNull()
        val snsInfoClass = runCatching { ClassLoaders.HYBRID.loadClass(SNS_INFO_CLASS) }.getOrNull()
        if (baseItem == null || snsInfoClass == null) {
            WeLogger.w(TAG, "锚点缺失 baseItem=$baseItem snsInfo=$snsInfoClass")
            return false
        }

        val bind = baseItem.declaredMethods.firstOrNull { method ->
            val types = method.parameterTypes
            types.size == 7 && types[2] == snsInfoClass
        }
        if (bind == null) {
            WeLogger.w(TAG, "行绑定方法未匹配")
            return false
        }
        XposedBridge.hookMethod(bind, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val info = param.args.getOrNull(2) ?: return
                val id = (KavaReflector.readField(info, "field_snsId") as? Number)?.toLong() ?: return
                rowContext.set(RowContext(id, SystemClock.uptimeMillis()))
            }
        })

        // 文本设置有两个常用重载，只挂其中一个会漏掉相当一部分场景
        val signatures = listOf<Array<Class<*>>>(
            arrayOf(CharSequence::class.java),
            arrayOf(CharSequence::class.java, TextView.BufferType::class.java),
        )
        var installed = 0
        for (types in signatures) {
            val method = runCatching { TextView::class.java.getDeclaredMethod("setText", *types) }.getOrNull()
            if (method == null) {
                WeLogger.w(TAG, "TextView#setText(${types.joinToString { it.simpleName }}) 未解析")
                continue
            }
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val ctx = rowContext.get() ?: return
                    if (SystemClock.uptimeMillis() - ctx.at > CONTEXT_TTL_MS) {
                        rowContext.remove()
                        return
                    }
                    val tv = param.thisObject as? TextView ?: return
                    if (param.args[0] !is CharSequence) return
                    if (!isSnsWidget(tv)) return
                    if (!AntiMomentsDelete.isIntercepted(ctx.snsId)) return
                    logOnce("hit:${ctx.snsId}", "胶囊命中 sns=${ctx.snsId} tv=${tv.javaClass.simpleName}")
                    param.args[0] = decorate(param.args[0] as CharSequence, tv)
                }
            })
            installed++
        }
        if (installed == 0) return false
        WeLogger.i(TAG, "胶囊注入已安装: ${baseItem.simpleName}#${bind.name} -> TextView#setText×$installed")
        return true
    }

    /** 只认朋友圈自己的文本控件，避免同一次绑定里给别的控件加标记。 */
    private fun isSnsWidget(tv: TextView): Boolean {
        val name = tv.javaClass.name
        if (name.startsWith("$SNS_UI_PACKAGE.")) return true
        logOnce("cls:$name", "同一绑定期内的非朋友圈控件: $name")
        return false
    }

    private fun decorate(current: CharSequence, tv: TextView): CharSequence {
        val existing = (current as? Spanned)?.getSpans(0, current.length, MomentBadgeSpan::class.java)
        if (!existing.isNullOrEmpty()) return current
        val dark = (tv.context.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val builder = SpannableStringBuilder(current).append(' ')
        val end = builder.length
        builder.setSpan(
            MomentBadgeSpan(BADGE_TEXT, dark),
            end - 1,
            end,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        return builder
    }
}
