package h.Hchat.hooks.api.message

import android.content.Context
import android.content.Intent
import android.os.Looper
import com.Johnny.wcx.features.api.core.models.MessageInfo
import com.Johnny.wcx.features.api.core.models.MessageType
import com.Johnny.wcx.utils.HostInfo
import com.Johnny.wcx.utils.WeLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.api.model.WeChatMessage
import h.Hchat.hooks.api.model.WeChatMessageTypes
import h.Hchat.utils.KavaReflector
import java.io.File
import java.util.Collections
import java.util.IdentityHashMap

data class WeChatRetransmitPayload(
    val msgId: Long,
    val sourceTalker: String,
    val content: String,
    val retrType: Int,
    val msgFromScene: Int,
    val fileName: String,
    val length: Int
)

object WeChatRetransmitPayloadFactory {
    internal const val MSG_RETRANSMIT_UI = "com.tencent.mm.ui.transmit.MsgRetransmitUI"
    internal const val EXTRA_HCHAT_SILENT_REPEAT = "hchat_silent_repeat"

    internal enum class Submission { SUBMITTED, UNCONFIRMED, FAILED }

    internal fun startQuickRetransmit(
        fallbackContext: Context,
        talker: String,
        payload: WeChatRetransmitPayload,
        silentRepeat: Boolean = false
    ) {
        val activity = WeChatApis.currentActivity()?.currentActivity()
        val launchContext = activity ?: fallbackContext
        val intent = Intent()
        intent.setClassName(fallbackContext.packageName, MSG_RETRANSMIT_UI)
        if (activity == null) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        intent.putExtra("Retr_MsgQuickShare", true)
        intent.putExtra("Select_Conv_User", talker)
        intent.putExtra("custom_send_text", "")
        intent.putExtra("Retr_Msg_Type", payload.retrType)
        intent.putExtra("Retr_Msg_Id", payload.msgId)
        intent.putExtra("Retr_MsgTalker", payload.sourceTalker)
        intent.putExtra("Retr_Msg_content", payload.content)
        intent.putExtra("Retr_File_Name", payload.fileName)
        intent.putExtra("Edit_Mode_Sigle_Msg", true)
        intent.putExtra("Retr_MsgFromScene", payload.msgFromScene)
        intent.putExtra("Retr_show_success_tips", false)
        intent.putExtra("Retr_go_to_chattingUI", false)
        intent.putExtra("Retr_start_where_you_are", true)
        if (silentRepeat) intent.putExtra(EXTRA_HCHAT_SILENT_REPEAT, true)
        intent.putExtra("scene_from", 17)
        if (payload.length > 0) {
            intent.putExtra("Retr_length", payload.length)
        }
        launchContext.startActivity(intent)
    }

    /** Null allows file-based sending only if no usable source message can be forwarded. */
    @Suppress("DEPRECATION")
    internal fun submitChatVideo(message: MessageInfo, target: String): Submission? {
        if (target.isBlank()) return Submission.FAILED

        val token = message.imagePath.orEmpty()
        if (token.isBlank() || message.id <= 0 || message.talker.isBlank()) {
            // Keep original-quality messages from silently degrading to a local MP4.
            val hasOriginal = WeChatApis.media()?.videos()
                ?.hasOriginalVideo(token, message.actualContent) == true
            return if (hasOriginal) Submission.FAILED else null
        }

        val payload = WeChatRetransmitPayload(
            msgId = message.id,
            sourceTalker = message.talker,
            content = message.content,
            retrType = if (message.type == MessageType.MICRO_VIDEO) 11 else 1,
            msgFromScene = 2,
            fileName = token,
            length = 0
        )
        return try {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                startQuickRetransmit(HostInfo.application, target, payload)
            } else {
                runBlocking(Dispatchers.Main.immediate) {
                    startQuickRetransmit(HostInfo.application, target, payload)
                }
            }
            WeLogger.i("WeChatRetransmit", "已提交微信聊天视频转发 id=${message.id}")
            Submission.SUBMITTED
        } catch (e: RuntimeException) {
            if (e is NullPointerException && e.stackTrace.any {
                it.className == "android.app.Activity" && it.methodName == "cancelInputsAndStartExitTransition"
            }) {
                WeLogger.w("WeChatRetransmit", "微信聊天视频转发提交状态待确认 id=${message.id}", e)
                Submission.UNCONFIRMED
            } else {
                WeLogger.e("WeChatRetransmit", "启动微信聊天视频转发失败 id=${message.id}", e)
                Submission.FAILED
            }
        }
    }

    @JvmStatic
    fun build(
        message: WeChatMessage,
        nativeMessage: Any?
    ): WeChatRetransmitPayload? {
        val normalizedType = WeChatMessageTypes.normalize(message.type)
        val appMessage = isRetransmittableAppMessage(message)
        val content = retransmitContent(message, appMessage)
        val fileName = when {
            message.isImage() -> resolveImagePath(message, nativeMessage).orEmpty()
            message.isVideo() || normalizedType == 62 -> resolveVideoPath(message).orEmpty()
            else -> message.imagePath.orEmpty()
        }
        val retrType = when {
            appMessage -> {
                if (content.isBlank()) return null
                retransmitTypeForAppMsg(message)
            }
            message.isText() -> {
                if (content.isBlank()) return null
                4
            }
            message.isShareCard() -> {
                if (content.isBlank()) return null
                8
            }
            message.isImage() -> {
                if (fileName.isBlank()) return null
                0
            }
            message.isEmoji() -> {
                if (content.isBlank() && fileName.isBlank()) return null
                5
            }
            message.isLocation() -> {
                if (content.isBlank()) return null
                9
            }
            message.isVideo() || normalizedType == 62 -> {
                if (fileName.isBlank()) return null
                if (normalizedType == 62) 11 else 1
            }
            else -> return null
        }
        return WeChatRetransmitPayload(
            msgId = message.msgId,
            sourceTalker = message.talker.ifBlank { WeChatApis.chatPage()?.currentTalker().orEmpty() },
            content = content,
            retrType = retrType,
            msgFromScene = if (appMessage) 1 else 2,
            fileName = fileName,
            length = parseVideoLength(content)
        )
    }

    private fun resolveImagePath(
        message: WeChatMessage,
        nativeMessage: Any?
    ): String? {
        val tokens = imagePathTokens(message, nativeMessage)
        val nativeCandidates = imageNativeMessageCandidates(message.msgId, nativeMessage)
        val imageApi = WeChatApis.media()?.images()
        val nativePaths = LinkedHashSet<String>()
        for (candidate in nativeCandidates) {
            imageApi?.resolveBestAvailablePath(candidate)
                ?.takeIf { it.isNotBlank() }
                ?.let(nativePaths::add)
        }
        val directPaths = tokens.mapNotNullTo(LinkedHashSet<String>(), ::existingFilePath)
        val resolvedPaths = tokens.mapNotNullTo(LinkedHashSet<String>()) { token ->
            imageApi?.resolvePathToken(token)?.takeIf { it.isNotBlank() }
        }
        val availablePaths = LinkedHashSet<String>().apply {
            addAll(nativePaths)
            addAll(directPaths)
            addAll(resolvedPaths)
        }
        return availablePaths.maxByOrNull { File(it).length() }
            ?: tokens.firstOrNull()?.takeIf { allowRawImageTokenFallback() }
    }

    private fun resolveVideoPath(message: WeChatMessage): String? {
        val token = message.imagePath.trim()
        if (token.isBlank()) return null
        val direct = File(token)
        if (direct.isFile) return direct.absolutePath
        return WeChatApis.media()?.videos()?.resolvePathToken(token)?.takeIf { it.isNotBlank() }
            ?: token
    }

    private fun imageNativeMessageCandidates(msgId: Long, source: Any?): List<Any> {
        val result = ArrayList<Any>()
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        fun add(candidate: Any?) {
            candidate ?: return
            for (value in nativeMessageCandidates(candidate)) {
                if (visited.add(value)) result += value
            }
        }
        add(runCatching { WeChatApis.database()?.nativeMessageById(msgId) }.getOrNull())
        add(source)
        return result
    }

    private fun imagePathTokens(message: WeChatMessage, nativeMessage: Any?): List<String> {
        val result = LinkedHashSet<String>()
        fun add(value: String?) {
            value?.trim()?.takeIf { it.isNotEmpty() }?.let(result::add)
        }
        add(message.imagePath)
        add(WeChatMessage.xmlAttr(message.content, "imgpath"))
        add(WeChatMessage.xmlAttr(message.bodyContent(), "imgpath"))
        add(WeChatMessage.xmlTag(message.content, "imgpath"))
        add(WeChatMessage.xmlTag(message.bodyContent(), "imgpath"))
        nativeMessage?.let { source ->
            nativeMessageCandidates(source).forEach { candidate ->
                add(readMessageValue(candidate, "getImgPath", "field_imgPath", "imgPath") as? String)
            }
        }
        return result.toList()
    }

    private fun existingFilePath(value: String?): String? {
        val file = File(value?.trim().orEmpty())
        return file.absolutePath.takeIf { file.isFile }
    }

    private fun nativeMessageCandidates(source: Any): List<Any> {
        val result = ArrayList<Any>()
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        result += source
        visited.add(source)
        val sourceMsgId = messageId(source)
        var current: Class<*>? = source.javaClass
        while (current != null && current != Any::class.java) {
            for (field in KavaReflector.declaredFields(current)) {
                val value = KavaReflector.readField(field, source) ?: continue
                if (!visited.add(value)) continue
                if (!value.javaClass.name.startsWith("com.tencent.mm.storage.") && sourceMsgId <= 0L) continue
                if (sourceMsgId > 0L && messageId(value) != sourceMsgId) continue
                result += value
            }
            current = current.superclass
        }
        return result
    }

    private fun messageId(message: Any): Long {
        for (name in arrayOf("getMsgId", "getMsgID", "getId")) {
            (KavaReflector.invokeMethod(message, name) as? Number)?.toLong()?.takeIf { it > 0L }?.let { return it }
        }
        for (name in arrayOf("field_msgId", "msgId", "msgID", "id")) {
            (KavaReflector.readField(message, name) as? Number)?.toLong()?.takeIf { it > 0L }?.let { return it }
        }
        return 0L
    }

    private fun readMessageValue(source: Any, getter: String, fieldName: String, fallbackField: String): Any? {
        KavaReflector.invoke(KavaReflector.findMethod(source.javaClass, getter), source)?.let { return it }
        KavaReflector.readField(source, fieldName)?.let { return it }
        return KavaReflector.readField(source, fallbackField)
    }

    private fun allowRawImageTokenFallback(): Boolean {
        val version = WeChatApis.version()?.current()
        return !version?.versionName.orEmpty().startsWith("8.0.49") && version?.versionCode != 2600L
    }

    @JvmStatic
    fun isRetransmittableAppMessage(message: WeChatMessage): Boolean {
        if (message.isApp() || message.isQuote()) return true
        val body = message.bodyContent()
        return body.contains("<appmsg", ignoreCase = true) && body.contains("</appmsg>", ignoreCase = true)
    }

    private fun retransmitContent(message: WeChatMessage, appMessage: Boolean): String {
        val raw = message.content.orEmpty()
        val body = message.bodyContent()
        return when {
            appMessage -> body.ifBlank { raw }
            message.isShareCard() -> body.ifBlank { raw }
            message.isText() && message.isGroupChat() -> body.ifBlank { raw }
            else -> raw
        }
    }

    private fun retransmitTypeForAppMsg(message: WeChatMessage): Int {
        return when (message.appMsgType()) {
            57 -> 2
            16 -> 14
            19, 24 -> 10
            51 -> 18
            63 -> 23
            73 -> 22
            75 -> 12
            82 -> 30
            88 -> 31
            94 -> 33
            106 -> 36
            111 -> 37
            113 -> 38
            119, 120 -> 40
            129 -> 42
            else -> 2
        }
    }

    private fun parseVideoLength(content: String): Int {
        return Regex("<(?:length|voicelength)>(\\d+)</(?:length|voicelength)>", RegexOption.IGNORE_CASE)
            .find(content)
            ?.groupValues
            ?.getOrNull(1)
            ?.toIntOrNull()
            ?: 0
    }
}
