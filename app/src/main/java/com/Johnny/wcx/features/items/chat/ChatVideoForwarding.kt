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

    suspend fun prepare(message: MessageInfo, operation: String): Result<String> {
        val trace = "op=$operation msgId=${message.id}"
        val token = message.imagePath.orEmpty()
        val videos = WeChatApis.media()?.videos()
        val native = videos?.resolveDownloadInfo(token)
        val xml = message.actualContent
        fun value(name: String) =
            WeChatMessage.xmlAttr(xml, name).ifBlank { WeChatMessage.xmlTag(xml, name) }

        val nativeSize = native?.totalLength?.takeIf { it > 0L }
        val xmlSize = value("length").toLongOrNull()?.takeIf { it > 0L }
        val size = nativeSize ?: xmlSize ?: 0L
        val localPath = videos?.resolvePathToken(token).orEmpty()
        if (File(localPath).isComplete(size)) {
            WeLogger.i(TAG, "Video input $trace source=host inputBytes=${File(localPath).length()} expectedBytes=$size")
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
            WeLogger.i(TAG, "Video input $trace source=restore inputBytes=${File(corrected).length()} expectedBytes=$size")
            return Result.success(corrected)
        }

        WeLogger.i(TAG, "Video local lookup $trace host=${fileState(localPath, size)} " +
            "restore=${fileState(corrected.orEmpty(), size)} nativeBytes=$nativeSize xmlBytes=$xmlSize")
        val url = native?.cdnUrl.orEmpty().ifBlank { value("cdnvideourl") }
        val key = native?.aesKey.orEmpty().ifBlank { value("aeskey") }
        if (videos == null || url.isBlank() || key.isBlank()) {
            return Result.failure(IllegalStateException("本地视频不可用，请先打开原视频下载"))
        }
        val md5 = native?.md5.orEmpty().ifBlank { value("md5").ifBlank { value("newmd5") } }
        return download(videos, trace, md5, url, key, size)
    }

    fun submit(talker: String, path: String, messageId: Long, operation: String): Boolean {
        val inputBytes = File(path).length()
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
        WeLogger.i(TAG, "Video submit op=$operation msgId=$messageId route=$route inputBytes=$inputBytes accepted=$accepted")
        return accepted
    }

    private suspend fun download(
        videos: WeChatVideoApi,
        trace: String,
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
        WeLogger.i(TAG, "Video download request $trace expectedBytes=$size")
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
            val downloaded = withTimeoutOrNull(DOWNLOAD_TIMEOUT_MS) { result.await() }
            if (downloaded == null) {
                WeLogger.w(TAG, "Video download result $trace status=timeout")
                return Result.failure(IllegalStateException("视频下载超时"))
            }
            val path = downloaded.getOrNull()
            if (path != null) {
                WeLogger.i(TAG, "Video download result $trace status=ready downloadedBytes=${File(path).length()} expectedBytes=$size")
            } else {
                WeLogger.w(TAG, "Video download result $trace status=failed")
            }
            downloaded
        } finally {
            result.cancel()
        }
    }

    private fun fileState(path: String, expectedSize: Long): String {
        if (path.isBlank()) return "noPath"
        val file = File(path)
        if (!file.isFile) return "missing"
        val bytes = file.length()
        return when {
            bytes <= 0L -> "empty"
            bytes < expectedSize -> "short($bytes)"
            else -> "ready($bytes)"
        }
    }

    private fun File.isComplete(expectedSize: Long): Boolean =
        isFile && length().let { it > 0L && it >= expectedSize }
}
