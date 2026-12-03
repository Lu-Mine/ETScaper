package cn.xlumi.etscaper.core.protocol

import cn.xlumi.etscaper.core.model.EtsException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.ByteArrayOutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * 阿里云 OSS 直传（对应 client.py:388-447 的 oss_upload_form）。
 *
 * 表单字段顺序与 Python 一致：name / key / OSSAccessKeyId / policy / signature /
 * callback，最后才是 file 二进制段。三次重试，退避 2s、4s。
 */
object OssUploader {

    data class OssConfig(
        val host: String = "",
        val dir: String = "",
        val accessId: String = "",
        val policy: String = "",
        val signature: String = "",
        val callback: String = "",
    )

    fun upload(
        config: OssConfig,
        fileName: String,
        content: ByteArray,
        http: OkHttpClient = EtsClient.companionClient,
    ): String {
        val base = config.host.trim().trimEnd('/').let {
            if (it.startsWith("http")) it else "https://$it"
        }
        if (base.length <= "https://".length) {
            throw EtsException("OSS 配置缺少 host", EtsException.Kind.BUSINESS)
        }
        val boundary = "------------------------" + UUID.randomUUID().toString().replace("-", "")
        val buffer = ByteArrayOutputStream()
        fun field(name: String, value: String) {
            buffer.write("--$boundary\r\n".toByteArray())
            buffer.write("Content-Disposition: form-data; name=\"$name\"\r\n\r\n".toByteArray())
            buffer.write(value.toByteArray())
            buffer.write("\r\n".toByteArray())
        }
        field("name", fileName)
        field("key", config.dir + fileName)
        field("OSSAccessKeyId", config.accessId)
        field("policy", config.policy)
        field("signature", config.signature)
        field("callback", config.callback)
        buffer.write("--$boundary\r\n".toByteArray())
        buffer.write(
            "Content-Disposition: form-data; name=\"file\"; filename=\"$fileName\"\r\n".toByteArray(),
        )
        buffer.write("Content-Type: application/octet-stream\r\n\r\n".toByteArray())
        buffer.write(content)
        buffer.write("\r\n".toByteArray())
        buffer.write("--$boundary--\r\n".toByteArray())
        val body = buffer.toByteArray()

        val client = http.newBuilder()
            .readTimeout(EtsConfig.DOWNLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .build()
        var lastError: Exception? = null
        for (attempt in 0 until 3) {
            try {
                val request = Request.Builder()
                    .url(base)
                    .header("Content-Type", "multipart/form-data; boundary=$boundary")
                    .post(body.toRequestBody("multipart/form-data; boundary=$boundary".toMediaType()))
                    .build()
                client.newCall(request).execute().use { response ->
                    if (response.isSuccessful) {
                        return "$base/${config.dir}$fileName"
                    }
                    lastError = EtsException(
                        "OSS 上传响应 ${response.code}：${response.body?.string()?.take(200).orEmpty()}",
                        EtsException.Kind.NETWORK,
                    )
                }
            } catch (exc: Exception) {
                lastError = exc
            }
            if (attempt < 2) {
                runCatching { Thread.sleep(2000L * (attempt + 1)) }
            }
        }
        throw EtsException(
            "OSS 上传失败：${lastError?.message}",
            EtsException.Kind.NETWORK,
            lastError,
        )
    }
}
