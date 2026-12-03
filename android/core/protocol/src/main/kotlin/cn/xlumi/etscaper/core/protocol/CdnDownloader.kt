package cn.xlumi.etscaper.core.protocol

import cn.xlumi.etscaper.core.model.ErrorMessages
import cn.xlumi.etscaper.core.model.EtsException
import cn.xlumi.etscaper.core.model.TaskCancelledException
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/**
 * 资源包下载（对应 client.py:277-380）。
 *
 * 大包动辄十几 MB，流式读取每 32 KB 检查一次取消标记并汇报真实字节进度。
 * 取消语义与 Python 的 threading.Event 等价：调用方传 CancellationSignal，
 * 协程取消时 ensureActive() 抛 CancellationException，这里翻译成
 * TaskCancelledException，由 engine 落成 TaskState.CANCELLED。
 */
class CdnDownloader(
    private val http: OkHttpClient = EtsClient.companionClient,
) {

    /** 取消探针：线程安全，engine 从任意协程置位。 */
    fun interface CancellationSignal {
        fun isCancelled(): Boolean
    }

    suspend fun download(
        url: String,
        onProgress: ((downloaded: Long, total: Long) -> Unit)? = null,
        cancelled: CancellationSignal? = null,
    ): ByteArray {
        val sink = java.io.ByteArrayOutputStream()
        streamTo(url, onProgress, cancelled) { buffer, length -> sink.write(buffer, 0, length) }
        return sink.toByteArray()
    }

    suspend fun downloadToFile(
        url: String,
        target: File,
        onProgress: ((downloaded: Long, total: Long) -> Unit)? = null,
        cancelled: CancellationSignal? = null,
    ): Long {
        target.parentFile?.mkdirs()
        var written = 0L
        try {
            target.outputStream().use { output ->
                streamTo(url, onProgress, cancelled) { buffer, length ->
                    output.write(buffer, 0, length)
                    written += length
                }
            }
        } catch (exc: Exception) {
            runCatching { target.delete() }
            throw exc
        }
        return written
    }

    private suspend fun streamTo(
        url: String,
        onProgress: ((Long, Long) -> Unit)?,
        cancelled: CancellationSignal?,
        sink: (ByteArray, Int) -> Unit,
    ) {
        val host = if (url.contains("cdn.subject.ets100.com")) {
            "cdn.subject.ets100.com"
        } else {
            "api.ets100.com"
        }
        val request = Request.Builder()
            .url(url)
            .header("Host", host)
            .header("User-Agent", EtsClient.USER_AGENT)
            .header("Accept", "*/*")
            .get()
            .build()
        val client = http.newBuilder()
            .readTimeout(EtsConfig.DOWNLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
        try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw EtsException("下载失败：HTTP ${response.code}", EtsException.Kind.NETWORK)
                }
                val total = response.header("Content-Length")?.trim()?.toLongOrNull() ?: 0L
                onProgress?.invoke(0L, total)
                val body = response.body ?: throw EtsException(
                    "下载失败：响应体为空",
                    EtsException.Kind.NETWORK,
                )
                val source = body.source()
                val buffer = ByteArray(CHUNK)
                var downloaded = 0L
                while (true) {
                    coroutineContext.ensureActive()
                    if (cancelled?.isCancelled() == true) throw TaskCancelledException("下载已终止")
                    val read = source.read(buffer, 0, buffer.size)
                    if (read <= 0) break
                    sink(buffer, read)
                    downloaded += read
                    onProgress?.invoke(downloaded, total)
                }
            }
        } catch (exc: TaskCancelledException) {
            throw exc
        } catch (exc: EtsException) {
            throw exc
        } catch (exc: Exception) {
            if (cancelled?.isCancelled() == true) throw TaskCancelledException("下载已终止")
            throw EtsException("下载失败：${ErrorMessages.explain(exc)}", EtsException.Kind.NETWORK, exc)
        }
    }

    companion object {
        private const val CHUNK = 32768

        /** CDN 地址拼接（对齐 resolve_cdn_url）：http 一律升到 https。 */
        fun resolveCdnUrl(baseUrl: String, contentUrl: String): String {
            var base = baseUrl.trim().ifEmpty { EtsConfig.CDN_BASE_URL }
            if (base.startsWith("http://")) base = "https://" + base.removePrefix("http://")
            val suffix = if (contentUrl.startsWith("/")) contentUrl else "/$contentUrl"
            return base.trimEnd('/') + suffix
        }
    }
}
