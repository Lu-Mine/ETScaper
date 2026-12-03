package cn.xlumi.etscaper.core.protocol

import cn.xlumi.etscaper.core.model.EtsException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * 云端协议客户端（对应 client.py:203-262）。
 *
 * 只有 api.ets100.com 这一条链走 ETS 的宽松 TLS；托管模式（ets.xlumi.cn）必须用
 * 系统默认校验，两条链绝不共用一个 OkHttpClient。
 */
class EtsClient(
    private val secret: String,
    private val http: OkHttpClient = companionClient,
) {

    val secretConfigured: Boolean get() = secret.isNotEmpty()

    /** 发请求并解包 body，同时校验 code。 */
    fun post(
        route: String,
        params: Map<String, JsonElement>,
        timeoutSeconds: Long = EtsConfig.TIMEOUT_SECONDS,
    ): JsonObject {
        val raw = postRaw(route, params, timeoutSeconds)
        checkCode(raw, route)
        return EtsSignature.extractBody(raw)
    }

    /** 只发请求、不校验 code，返回整包响应（排查用）。 */
    fun postRaw(
        route: String,
        params: Map<String, JsonElement>,
        timeoutSeconds: Long = EtsConfig.TIMEOUT_SECONDS,
    ): JsonObject {
        if (secret.isEmpty()) {
            throw EtsException(
                "签名密钥为空，无法签名。",
                EtsException.Kind.CONFIG,
            )
        }
        val url = "${EtsConfig.API_BASE_URL}/${route.trimStart('/')}"
        val payload = EtsSignature.buildPayload(route, params, secret)
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "*/*")
            .post(payload.toRequestBody(FORM_MEDIA_TYPE))
            .build()
        val client = if (timeoutSeconds == EtsConfig.TIMEOUT_SECONDS) http else http.newBuilder()
            .connectTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .readTimeout(timeoutSeconds, TimeUnit.SECONDS)
            .build()
        val text = try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw EtsException(
                        "请求 $route 失败：HTTP ${response.code}",
                        EtsException.Kind.NETWORK,
                    )
                }
                response.body?.string().orEmpty()
            }
        } catch (exc: EtsException) {
            throw exc
        } catch (exc: Exception) {
            throw EtsException(
                "请求 $route 失败：${describe(exc)}",
                EtsException.Kind.NETWORK,
                exc,
            )
        }
        return try {
            EtsSignature.parseJson(text)
        } catch (exc: Exception) {
            throw EtsException(
                "请求 $route 响应不是合法 JSON：${text.take(200)}",
                EtsException.Kind.NETWORK,
                exc,
            )
        }
    }

    /** 公共参数（不含 token）。 */
    fun commonParams(token: String): Map<String, JsonElement> = EtsSignature.paramsOf(
        "sn" to EtsConfig.SN,
        "token" to token,
        "version" to EtsConfig.VERSION_LOGIN,
        "system" to EtsConfig.SYSTEM,
        "global_client_version" to EtsConfig.GLOBAL_CLIENT_VERSION,
        "sign_response" to 1,
    )

    companion object {
        const val USER_AGENT = "libcurl-agent/1.0"

        /** 异常信息常常是 null，把类名与第一条 cause 一起带出来，否则排查等于瞎猜。 */
        fun describe(exc: Throwable): String {
            val name = exc::class.java.name.substringAfterLast('.')
            val message = exc.message?.takeIf { it.isNotBlank() }
            val firstCause = generateSequence(exc.cause) { it.cause }
                .take(3)
                .mapNotNull { cause -> cause.message?.takeIf { it.isNotBlank() }?.let { "${cause::class.java.simpleName}: $it" } }
                .firstOrNull()
            return listOfNotNull(message ?: name, firstCause).distinct().joinToString(" / ")
        }
        private val FORM_MEDIA_TYPE = "application/x-www-form-urlencoded".toMediaType()

        /** 只对 ETS 两个域名放开校验的客户端。 */
        val companionClient: OkHttpClient by lazy { buildEtsClient() }

        private fun buildEtsClient(): OkHttpClient {
            val trustManager = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
                override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val sslContext = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf<javax.net.ssl.TrustManager>(trustManager), SecureRandom())
            }
            return OkHttpClient.Builder()
                .sslSocketFactory(sslContext.socketFactory, trustManager)
                .hostnameVerifier { host, _ -> host.lowercase() in EtsConfig.ALLOWED_HOSTS }
                .connectTimeout(EtsConfig.TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(EtsConfig.DOWNLOAD_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }

        /** code 校验（对齐 _check_code）：0 与 -999 视为成功，20004 视作登录态失效。 */
        private fun checkCode(obj: JsonObject, route: String) {
            val raw = obj["code"] ?: return
            val code = raw.jsonPrimitive.intOrNull ?: return
            if (code == 0 || code == -999) return
            val message = obj["msg"].str("")
            if (code == 20004) {
                throw cn.xlumi.etscaper.core.model.LoginRequiredException(
                    if (message.isNotEmpty()) message else "登录态已失效（20004）",
                )
            }
            throw EtsException(
                "$route 失败：${if (message.isNotEmpty()) message else "未知错误"} ($code)",
            )
        }
    }
}
