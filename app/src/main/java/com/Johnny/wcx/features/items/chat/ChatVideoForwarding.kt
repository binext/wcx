package com.Johnny.wcx.features.items.chat

import com.Johnny.wcx.features.api.core.WeMessageApi
import com.Johnny.wcx.features.api.core.WeServiceApi
import com.Johnny.wcx.features.api.core.models.MessageInfo
import com.Johnny.wcx.features.api.core.models.MessageType
import com.Johnny.wcx.utils.HostInfo
import com.Johnny.wcx.utils.WeLogger
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.api.media.WeChatVideoApi
import h.Hchat.hooks.api.model.WeChatMessage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.UUID

internal object ChatVideoForwarding {
    private const val TAG = "ChatVideoForwarding"
    private const val DOWNLOAD_TIMEOUT_MS = 90_000L
    private const val CACHE_MAX_AGE_MS = 24 * 60 * 60 * 1000L

    @Suppress("DEPRECATION")
    fun supports(message: MessageInfo): Boolean =
        message.type == MessageType.VIDEO || message.type == MessageType.MICRO_VIDEO

    suspend fun prepare(message: MessageInfo): Result<String> {
        val token = message.imagePath.orEmpty()
        val videos = WeChatApis.media()?.videos()
        val native = videos?.resolveDownloadInfo(token)
        val xml = message.actualContent
        fun value(name: String) =
            WeChatMessage.xmlAttr(xml, name).ifBlank { WeChatMessage.xmlTag(xml, name) }

        val size = native?.totalLength?.takeIf { it > 0L }
            ?: value("length").toLongOrNull()?.coerceAtLeast(0L)
            ?: 0L
        val localPath = videos?.resolvePathToken(token).orEmpty()
        if (File(localPath).isComplete(size)) {
            WeLogger.i(TAG, "本地视频就绪 msgId=${message.id} source=host")
            return Result.success(localPath)
        }

        val restored = runCatching { WeServiceApi.getVideoMp4PathFromMsgInfo(message) }
            .onFailure { WeLogger.w(TAG, "微信路径恢复失败 msgId=${message.id}", it) }
            .getOrNull()
        val candidate = restored.orEmpty().ifBlank {
            token.takeIf { it.matches(Regex("[A-Za-z0-9_-]+(?:\\.mp4)?")) }
                ?.let { if (it.endsWith(".mp4")) it else "$it.mp4" }.orEmpty()
        }
        val corrected = candidate.takeIf { it.isNotBlank() }?.let(WeMessageApi::resolveUsableVideoPath)
        if (corrected != null && File(corrected).isComplete(size)) {
            WeLogger.i(TAG, "本地视频就绪 msgId=${message.id} source=restore")
            return Result.success(corrected)
        }

        val url = native?.cdnUrl.orEmpty().ifBlank { value("cdnvideourl") }
        val key = native?.aesKey.orEmpty().ifBlank { value("aeskey") }
        if (videos == null || url.isBlank() || key.isBlank()) {
            return Result.failure(IllegalStateException("本地视频不可用，请先打开原视频下载"))
        }
        val md5 = native?.md5.orEmpty().ifBlank { value("md5").ifBlank { value("newmd5") } }
        return download(videos, message.id, md5, url, key, size)
    }

    fun submit(talker: String, path: String): Boolean {
        val media = WeChatApis.media()
        val modern = media?.modernVideoSender()
        val legacy = media?.videos()
        val route: String
        val accepted: Boolean
        when {
            modern?.prepare() == true -> {
                route = "SendVideoTask"
                accepted = modern.send(talker, path, thumbDirectory = null)
            }
            legacy?.canSendSilently() == true -> {
                route = "CopyVideoTask"
                accepted = legacy.send(talker, path)
            }
            else -> {
                route = "ImportMultiVideo"
                accepted = WeMessageApi.sendVideo(talker, path)
            }
        }
        WeLogger.i(TAG, "视频发送任务 route=$route accepted=$accepted")
        return accepted
    }

    private suspend fun download(
        videos: WeChatVideoApi,
        messageId: Long,
        md5: String,
        url: String,
        key: String,
        size: Long,
    ): Result<String> {
        val cache = File(HostInfo.application.cacheDir, "wcx-forward-video")
        if (!cache.isDirectory && !cache.mkdirs() && !cache.isDirectory) {
            return Result.failure(IllegalStateException("无法创建视频缓存目录"))
        }
        // 微信异步读取源文件，成功提交后保留下载文件供微信复制。
        val expiration = System.currentTimeMillis() - CACHE_MAX_AGE_MS
        cache.listFiles()?.filter { it.lastModified() in 1 until expiration }?.forEach { it.delete() }
        val target = File(cache, "${UUID.randomUUID()}.mp4")
        val result = CompletableDeferred<Result<String>>()
        WeLogger.i(TAG, "开始下载视频 msgId=$messageId expectedBytes=$size")
        val submitted = videos.downloadCdn(md5, url, key, target.absolutePath,
            object : WeChatVideoApi.DownloadCallback {
                override fun onSuccess(file: File) {
                    if (file.isComplete(size)) {
                        if (!result.complete(Result.success(file.absolutePath))) target.delete()
                    } else {
                        onError("视频下载文件不完整")
                    }
                }

                override fun onError(message: String) {
                    target.delete()
                    result.complete(Result.failure(IllegalStateException(message)))
                }
            })
        if (!submitted && !result.isCompleted) {
            target.delete()
            result.complete(Result.failure(IllegalStateException("视频下载任务提交失败")))
        }
        return try {
            withTimeoutOrNull(DOWNLOAD_TIMEOUT_MS) { result.await() }
                ?: Result.failure(IllegalStateException("视频下载超时"))
        } finally {
            result.cancel()
        }
    }

    private fun File.isComplete(expectedSize: Long): Boolean =
        isFile && length().let { it > 0L && it >= expectedSize }
}
