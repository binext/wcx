package com.Johnny.wcx.features.items.moments

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.Johnny.wcx.features.api.core.WeApi
import com.Johnny.wcx.features.api.ui.MomentsNotifyApi
import com.Johnny.wcx.features.api.ui.WeMomentsApi
import com.Johnny.wcx.features.core.ClickableFeature
import com.Johnny.wcx.features.core.Feature
import com.Johnny.wcx.preferences.WePrefs.Companion.prefOption
import com.Johnny.wcx.ui.content.AlertDialogContent
import com.Johnny.wcx.ui.content.Button
import com.Johnny.wcx.ui.content.m3.SwitchWidget
import com.Johnny.wcx.ui.utils.showComposeDialog
import com.Johnny.wcx.utils.WeLogger
import de.robv.android.xposed.XC_MethodHook

/**
 * 朋友圈评论防撤回（v2.0 通知层路线，RT 同构）。
 *
 * hook f3.L 删除通知处理（type=9）：按 pi6.p 在 SnsObject.CommentUserList 里匹配评论，
 * 确认后吞通知 —— 本地删库根本不发生，评论原样保留。自己删的评论默认放行（开关控制）。
 *
 * 标记：渲染层文字前缀「[拦截删除] 」，挂两条路：
 *  - 旧流 BaseTimeLineItem.E：替换 args[1]/args[2] 文本；
 *  - 新流 ImproveInteractionLayout.j/k：替换返回的 CharSequence。
 * 不改 DB 任何字段（不写 commentflag、不动 curActionBuf）。
 */
@Feature(name = "朋友圈评论防撤回", categories = ["朋友圈"], description = "拦截朋友圈评论删除通知并加文字前缀标记")
object AntiMomentCommentsDelete : ClickableFeature() {

    private const val TAG = "AntiMomentCommentsDelete"

    /** 防删除自己的评论：默认关（自己删评论正常放行）。 */
    private var antiDeleteSelf by prefOption("moments_comments_anti_delete_self", false)

    private val PREFIX get() = "${AntiMomentsDelete.INTERCEPT_MARKER} "

    override fun onClick(context: ComponentActivity) {
        showComposeDialog(context) {
            var selfInput by remember { mutableStateOf(antiDeleteSelf) }
            AlertDialogContent(
                title = { Text("朋友圈评论防撤回") },
                text = {
                    SwitchWidget(
                        iconPlaceholder = true,
                        title = "防删除自己的评论",
                        description = "开启后自己删除的评论也会被拦截保留；关闭时自己删评论正常放行",
                        checked = selfInput,
                        onCheckedChange = {
                            selfInput = it
                            antiDeleteSelf = it
                        },
                    )
                },
                confirmButton = { Button(onClick = { onDismiss() }) { Text("确定") } },
            )
        }
    }

    override fun onEnable() {
        MomentsNotifyApi.ensureLoaded()
        if (MomentsNotifyApi.methodCommentDeleteNotify.isPlaceholder) {
            WeLogger.e(TAG, "f3.L 评论删除通知入口未解析（需微信 8.0.80/3220），评论防撤回不生效")
        } else {
            MomentsNotifyApi.methodCommentDeleteNotify.hookBefore {
                if (!isActive) return@hookBefore
                handleCommentDeleteNotify(this)
            }
            WeLogger.i(TAG, "enabled: f3.L 通知层拦截已挂, antiDeleteSelf=$antiDeleteSelf")
        }

        // 旧流评论渲染：E(View, CharSequence, CharSequence, int, int, jj6, lu)
        if (!MomentsNotifyApi.methodBaseItemCommentRender.isPlaceholder) {
            MomentsNotifyApi.methodBaseItemCommentRender.hookBefore {
                if (!isActive) return@hookBefore
                try {
                    val comment = args.getOrNull(5) ?: return@hookBefore
                    val wrapper = args.getOrNull(6) ?: return@hookBefore
                    val info = MomentsNotifyApi.snsInfoFromCommentWrapper(wrapper) ?: return@hookBefore
                    if (!MomentsNotifyApi.snsValid(info)) return@hookBefore
                    if (!MomentsNotifyApi.commentRetainable(comment)) return@hookBefore
                    val snsId = MomentsNotifyApi.snsId(info)
                    val commentId = MomentsNotifyApi.commentSvrId(comment)
                    if (!MomentsNotifyApi.isCommentRetained(snsId, commentId)) return@hookBefore
                    (args[1] as? CharSequence)?.let { args[1] = prefix(it) }
                    (args[2] as? CharSequence)?.let { args[2] = prefix(it) }
                } catch (t: Throwable) {
                    WeLogger.w(TAG, "旧流评论前缀异常", t)
                }
            }
        }

        // 新流评论渲染：j(p, boolean, int) / k(p, ImproveCommentView, int)，返回 CharSequence
        listOf(
            MomentsNotifyApi.methodImproveCommentRenderJ,
            MomentsNotifyApi.methodImproveCommentRenderK,
        ).forEach { m ->
            if (m.isPlaceholder) return@forEach
            m.hookAfter {
                if (!isActive) return@hookAfter
                val text = result as? CharSequence ?: return@hookAfter
                try {
                    val provider = args.getOrNull(0) ?: return@hookAfter
                    val index = args.getOrNull(2) as? Int ?: return@hookAfter
                    val info = MomentsNotifyApi.improveSnsInfo(provider) ?: return@hookAfter
                    if (!MomentsNotifyApi.snsValid(info)) return@hookAfter
                    val comment = MomentsNotifyApi.improveCommentList(provider).getOrNull(index) ?: return@hookAfter
                    if (!MomentsNotifyApi.commentRetainable(comment)) return@hookAfter
                    val snsId = MomentsNotifyApi.snsId(info)
                    val commentId = MomentsNotifyApi.commentSvrId(comment)
                    if (!MomentsNotifyApi.isCommentRetained(snsId, commentId)) return@hookAfter
                    result = prefix(text)
                } catch (t: Throwable) {
                    WeLogger.w(TAG, "新流评论前缀异常", t)
                }
            }
        }
        WeLogger.i(
            TAG,
            "enabled: 渲染前缀挂点 E=${!MomentsNotifyApi.methodBaseItemCommentRender.isPlaceholder} " +
                "J=${!MomentsNotifyApi.methodImproveCommentRenderJ.isPlaceholder} " +
                "K=${!MomentsNotifyApi.methodImproveCommentRenderK.isPlaceholder}"
        )
    }

    private fun prefix(text: CharSequence): CharSequence {
        if (text.startsWith(AntiMomentsDelete.INTERCEPT_MARKER)) return text
        return "$PREFIX$text"
    }

    /**
     * f3.L(qi6, pi6, long snsId, long, String, n3) → boolean。
     * args[1]=pi6（h=9, p=评论id），args[2]=snsId。
     * RT case5 同构：账号可用 → 行有效 → sourceType≠0 → h==9 → CommentUserList 匹配
     * （m==评论id、s==0、作者非空、i>0、r≠0）→ 自己评论按开关放行 → w1.K1 确认 → 账号未切换 → 吞通知。
     */
    private fun handleCommentDeleteNotify(param: XC_MethodHook.MethodHookParam) {
        try {
            val self = WeApi.selfWxId
            if (self.isEmpty()) return
            val pi6 = param.args.getOrNull(1) ?: return
            val snsId = param.args.getOrNull(2) as? Long ?: return
            if (MomentsNotifyApi.notifyType(pi6) != MomentsNotifyApi.NOTIFY_TYPE_COMMENT_DELETE) return
            val commentId = MomentsNotifyApi.notifyCommentId(pi6)
            if (commentId == 0) return
            val info = WeMomentsApi.getSnsInfoBySnsId(snsId) ?: return
            if (!MomentsNotifyApi.snsValid(info)) return
            if (MomentsNotifyApi.snsSourceType(info) == 0) return
            val comment = MomentsNotifyApi.commentList(info).firstOrNull {
                MomentsNotifyApi.commentSvrId(it) == commentId && MomentsNotifyApi.commentRetainable(it)
            }
            if (comment == null) {
                WeLogger.i(
                    TAG,
                    "allow comment delete（评论未匹配/不可保留）: sns=$snsId cid=$commentId " +
                        "${MomentsNotifyApi.describeNotify(pi6)} ${MomentsNotifyApi.describeCommentList(info)}"
                )
                return
            }
            val author = MomentsNotifyApi.commentAuthor(comment)
            if (author == self && !antiDeleteSelf) {
                WeLogger.i(TAG, "allow comment delete（自己的评论，开关关）: sns=$snsId cid=$commentId")
                return
            }
            if (!MomentsNotifyApi.confirmCommentDelete(snsId, commentId)) {
                WeLogger.i(TAG, "allow comment delete（K1 确认未通过）: sns=$snsId cid=$commentId")
                return
            }
            if (WeApi.selfWxId != self) {
                WeLogger.w(TAG, "SNS账号在删除通知期间改变，放行: sns=$snsId cid=$commentId")
                return
            }
            MomentsNotifyApi.retainComment(snsId, commentId)
            WeLogger.i(TAG, "blocked comment delete notify: sns=$snsId cid=$commentId author=$author self=$self")
            param.result = true
        } catch (t: Throwable) {
            WeLogger.e(TAG, "评论删除通知处理异常", t)
        }
    }
}