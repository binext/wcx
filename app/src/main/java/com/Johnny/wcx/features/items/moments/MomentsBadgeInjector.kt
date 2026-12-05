package com.Johnny.wcx.features.items.moments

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
 * 1. `BaseTimeLineItem` 的行绑定方法拿到当前行对应的 `SnsInfo`，把 snsId 放进线程上下文；
 * 2. 该行随后的文本设置（`TextView#setText`）若命中被拦记录，就在文本末尾追加胶囊。
 *
 * 绑定与文本设置发生在同一调用栈上，用 ThreadLocal 传递即可，不需要改数据模型。
 */
object MomentsBadgeInjector {

    private const val TAG = "MomentsBadgeInjector"
    private const val BASE_ITEM_CLASS = "com.tencent.mm.plugin.sns.ui.item.BaseTimeLineItem"
    private const val TEXT_VIEW_CLASS = "com.tencent.mm.plugin.sns.ui.improve.view.ImproveTextView"
    private const val BADGE_TEXT = "已拦截"

    private val bindingSnsId = ThreadLocal<Long?>()
    private val badged = java.util.WeakHashMap<TextView, Boolean>()

    fun install(): Boolean {
        val baseItem = runCatching { ClassLoaders.HYBRID.loadClass(BASE_ITEM_CLASS) }.getOrNull()
        val snsInfoClass = runCatching {
            ClassLoaders.HYBRID.loadClass("com.tencent.mm.plugin.sns.storage.SnsInfo")
        }.getOrNull()
        val textViewClass = runCatching { ClassLoaders.HYBRID.loadClass(TEXT_VIEW_CLASS) }.getOrNull()
        if (baseItem == null || snsInfoClass == null || textViewClass == null) {
            WeLogger.w(TAG, "锚点缺失 baseItem=$baseItem snsInfo=$snsInfoClass textView=$textViewClass")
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
                bindingSnsId.set((KavaReflector.readField(info, "field_snsId") as? Number)?.toLong())
            }

            override fun afterHookedMethod(param: MethodHookParam) {
                bindingSnsId.remove()
            }
        })

        // ImproveTextView 未必覆写 setText，挂父类再按实例类型过滤，命中率最高
        val setText = runCatching {
            TextView::class.java.getDeclaredMethod("setText", CharSequence::class.java)
        }.getOrNull()
        if (setText == null) {
            WeLogger.w(TAG, "TextView#setText 未解析")
            return false
        }
        XposedBridge.hookMethod(setText, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val snsId = bindingSnsId.get() ?: return
                if (!textViewClass.isInstance(param.thisObject)) return
                if (!AntiMomentsDelete.isIntercepted(snsId)) return
                val current = param.args[0] as? CharSequence ?: return
                val tv = param.thisObject as? TextView ?: return
                if (badged[tv] == true) return
                param.args[0] = decorate(current, tv)
                badged[tv] = true
            }
        })
        WeLogger.i(TAG, "胶囊注入已安装: ${baseItem.simpleName}#${bind.name} -> ${textViewClass.simpleName}")
        return true
    }

    private fun decorate(current: CharSequence, tv: TextView): CharSequence {
        val existing = (current as? Spanned)?.getSpans(0, current.length, MomentBadgeSpan::class.java)
        if (!existing.isNullOrEmpty()) return current
        val dark = (tv.context.resources.configuration.uiMode and
            android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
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
