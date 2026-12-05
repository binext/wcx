package com.Johnny.wcx.features.items.moments

import android.content.res.Configuration
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.view.View
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import h.Hchat.utils.KavaReflector
import com.Johnny.wcx.utils.WeLogger
import com.Johnny.wcx.utils.reflection.ClassLoaders

/**
 * 朋友圈「已拦截」胶囊注入。
 *
 * 直接在宿主的正文装配入口下手：`BaseTimeLineItem` 里那个
 * `(View, CharSequence, CharSequence, int, int, …, …)` 方法就是给这一行正文赋值的地方，
 * 两个 CharSequence 分别是标题段与正文段。被拦的记录在这里把胶囊插到文本前面，
 * 不依赖具体控件类型，因此不受控件换实现的影响。
 *
 * 行归属（snsId）由行绑定方法取到，用线程上下文带到正文装配这一步。
 */
object MomentsBadgeInjector {

    private const val TAG = "MomentsBadgeInjector"
    private const val BASE_ITEM_CLASS = "com.tencent.mm.plugin.sns.ui.item.BaseTimeLineItem"
    private const val SNS_INFO_CLASS = "com.tencent.mm.plugin.sns.storage.SnsInfo"
    private const val BADGE_TEXT = "已拦截"
    private const val CONTEXT_TTL_MS = 1500L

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

        // 行绑定：拿这一行的 SnsInfo，记下 snsId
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

        // 正文装配：两个 CharSequence 一起带上胶囊
        val textSetter = baseItem.declaredMethods.firstOrNull { method ->
            val types = method.parameterTypes
            types.size == 7 &&
                types[0] == View::class.java &&
                types[1] == CharSequence::class.java &&
                types[2] == CharSequence::class.java &&
                types[3] == Integer.TYPE &&
                types[4] == Integer.TYPE
        }
        if (textSetter == null) {
            WeLogger.w(TAG, "正文装配方法未匹配")
            return false
        }
        XposedBridge.hookMethod(textSetter, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val ctx = rowContext.get() ?: return
                if (SystemClock.uptimeMillis() - ctx.at > CONTEXT_TTL_MS) {
                    rowContext.remove()
                    return
                }
                if (!AntiMomentsDelete.isIntercepted(ctx.snsId)) return
                val view = param.args[0] as? View ?: return
                val dark = (view.context.resources.configuration.uiMode and
                    Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
                var changed = false
                for (index in 1..2) {
                    val current = param.args.getOrNull(index)
                    if (current != null && current !is CharSequence) continue
                    if (current is CharSequence && hasBadge(current)) continue
                    param.args[index] = decorate(current as? CharSequence, dark)
                    changed = true
                }
                if (changed) logOnce("hit:${ctx.snsId}", "胶囊命中 sns=${ctx.snsId} view=${view.javaClass.simpleName}")
            }
        })

        WeLogger.i(TAG, "胶囊注入已安装: ${baseItem.simpleName}#${bind.name} / 正文#${textSetter.name}")
        return true
    }

    private fun hasBadge(text: CharSequence): Boolean {
        if (text is Spanned && !text.getSpans(0, text.length, MomentBadgeSpan::class.java).isNullOrEmpty()) {
            return true
        }
        return text.startsWith(BADGE_TEXT)
    }

    private fun decorate(original: CharSequence?, dark: Boolean): CharSequence {
        val out = SpannableStringBuilder(BADGE_TEXT)
        out.setSpan(
            MomentBadgeSpan(BADGE_TEXT, dark),
            0,
            out.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        out.append(' ')
        if (original != null) out.append(original)
        return out
    }
}
