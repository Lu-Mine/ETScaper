package cn.xlumi.etscaper.data.remote

import cn.xlumi.etscaper.core.protocol.EtsSignature
import cn.xlumi.etscaper.core.protocol.strAt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/** xLumi ID 侧的失败：消息已经是可读文案，code 保留给调用方判断。 */
class XlumiIdException(
    message: String,
    val code: String = "",
    val twoFactorRequired: Boolean = false,
) : Exception(message)

/**
 * xLumi ID 的原生登录（直接把 id.xlumi.cn 的登录能力接进 App，不开网页）。
 *
 * 与网页端同一套后端接口，只是把浏览器里那几步搬到 OkHttp：
 *
 * 1. `GET {站点}/api/oidc/login` → 302 到 IdP 授权端点（state / PKCE 都由服务端持有）；
 * 2. `POST {idp}/api/auth/sign-in/email|username` → IdP 会话 Cookie；
 * 3. 再走一次授权端点：已登录就 302 到回调；需要授权确认就 `POST /api/auth/oauth2/consent`；
 * 4. 服务端换完 token 后 302 到 `{站点}/#oidc_ticket=…`，把一次性凭据交回去。
 *
 * 会话 Cookie 只活在这个对象里（内存），App 退出即失效；账号密码不落盘。
 */
class XlumiIdFlow(
    private val siteBase: String,
    private val idpBase: String = IDP_BASE,
) {

    private val cookies = PersistentCookieJar(MemoryCookieStore())
    private val http: OkHttpClient = OkHttpClient.Builder()
        .cookieJar(cookies)
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .build()

    private var authorizeUrl: String = ""
    private var scope: String = DEFAULT_SCOPE

    /** 授权端点地址（每次登录重新取一次：state 与 PKCE 都是服务端一次性的）。 */
    suspend fun prepare(): Unit = withContext(Dispatchers.IO) {
        val response = get(siteBase.trimEnd('/') + "/api/oidc/login")
        val location = response.location
            ?: throw XlumiIdException("无法发起身份验证，请稍后重试")
        authorizeUrl = location
        scope = runCatching { location.toHttpUrlOrNull()?.queryParameter("scope") }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: DEFAULT_SCOPE
    }

    /** 账号密码登录；返回 false 表示该账号还要求两步验证码。 */
    suspend fun signInWithPassword(account: String, password: String): Boolean = withContext(Dispatchers.IO) {
        val name = account.trim()
        if (name.isEmpty() || password.isEmpty()) {
            throw XlumiIdException("请填写 xLumi ID 账号和密码")
        }
        val path = if ("@" in name) "/api/auth/sign-in/email" else "/api/auth/sign-in/username"
        val payload = buildJsonObject {
            if ("@" in name) put("email", name.lowercase()) else put("username", name)
            put("password", password)
        }
        val body = postAuth(path, payload, fallback = "账号或密码不正确")
        val twoFactor = body.strAt("twoFactorRedirect") == "true"
        !twoFactor
    }

    /** 邮箱验证码登录第一步：把验证码发到邮箱。 */
    suspend fun requestEmailOtp(email: String) = withContext(Dispatchers.IO) {
        val value = email.trim().lowercase()
        if ("@" !in value) throw XlumiIdException("请填写完整邮箱地址")
        postAuth(
            "/api/auth/email-otp/send-verification-otp",
            buildJsonObject {
                put("email", value)
                put("type", "sign-in")
            },
            fallback = "验证码发送失败，请稍后重试",
        )
        Unit
    }

    /** 邮箱验证码登录第二步；返回 false 表示该账号还要求两步验证码。 */
    suspend fun signInWithEmailOtp(email: String, code: String): Boolean = withContext(Dispatchers.IO) {
        val value = email.trim().lowercase()
        val otp = code.trim()
        if ("@" !in value || otp.isEmpty()) throw XlumiIdException("请填写邮箱和 6 位验证码")
        val body = postAuth(
            "/api/auth/sign-in/email-otp",
            buildJsonObject {
                put("email", value)
                put("otp", otp)
            },
            fallback = "验证码错误或已过期",
        )
        body.strAt("twoFactorRedirect") != "true"
    }

    /** 两步验证码（TOTP / 备份码）。 */
    suspend fun verifyTwoFactor(code: String) = withContext(Dispatchers.IO) {
        val value = code.trim()
        if (value.isEmpty()) throw XlumiIdException("请填写两步验证码")
        postAuth(
            "/api/auth/two-factor/verify-totp",
            buildJsonObject { put("code", value) },
            fallback = "两步验证码不正确",
        )
        Unit
    }

    /**
     * 走完授权：拿一次性 ticket。
     *
     * 沿途要处理三种回包：302 继续跳、IdP 的授权确认页面（POST /oauth2/consent）、
     * 以及最终落到站点根路径上的 `#oidc_ticket=` / `#oidc_error=` 片段。
     */
    suspend fun authorize(): String = withContext(Dispatchers.IO) {
        if (authorizeUrl.isEmpty()) prepare()
        var current = authorizeUrl
        var consentTried = false
        repeat(MAX_HOPS) {
            val response = get(current)
            val location = response.location
            if (response.code in 300..399 && location != null) {
                val next = resolve(current, location)
                ticketOf(next)?.let { return@withContext it }
                errorOf(next)?.let { throw XlumiIdException(it) }
                current = next
                return@repeat
            }

            if (response.code == 200 && onIdp(current) && !consentTried) {
                consentTried = true
                current = grantConsent()
                return@repeat
            }

            throw XlumiIdException(
                if (onIdp(current)) {
                    "身份中心没有完成授权，请重试"
                } else {
                    "授权没有完成，请稍后重试"
                },
            )
        }
        throw XlumiIdException("授权流程超时，请重试")
    }

    private fun grantConsent(): String {
        val body = postAuth(
            "/api/auth/oauth2/consent",
            buildJsonObject {
                put("accept", true)
                put("scope", scope)
            },
            fallback = "授权确认失败，请重试",
        )
        val url = body.strAt("url")
        if (url.isEmpty()) throw XlumiIdException("授权确认后没有拿到跳转地址，请重试")
        return url
    }

    // -----------------------------------------------------------------------
    // HTTP
    // -----------------------------------------------------------------------

    private class Response(val code: Int, val body: String, val location: String?)

    private fun get(url: String): Response {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json, text/html;q=0.9")
            .header("User-Agent", USER_AGENT)
            .get()
            .build()
        return http.newCall(request).execute().use { response ->
            Response(
                code = response.code,
                body = if (response.isRedirect) "" else response.body?.string().orEmpty(),
                location = response.header("Location"),
            )
        }
    }

    /** 调 IdP 的 JSON 接口；失败时按网页端同一套策略给出可读文案。 */
    private fun postAuth(path: String, payload: JsonElement, fallback: String): JsonObject {
        val request = Request.Builder()
            .url(idpBase.trimEnd('/') + path)
            .header("Accept", "application/json")
            .header("Origin", idpBase.trimEnd('/'))
            .header("Referer", idpBase.trimEnd('/') + "/login")
            .header("User-Agent", USER_AGENT)
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val (code, text) = http.newCall(request).execute().use { response ->
            response.code to response.body?.string().orEmpty()
        }
        val body = runCatching { EtsSignature.parseJson(text) }.getOrNull()
        if (code in 200..299) return body ?: JsonObject(emptyMap())

        val errorCode = body?.strAt("code").orEmpty()
        if (errorCode == "INVALID_SIGNATURE") {
            throw XlumiIdException("授权请求已过期或签名无效，请重新登录", errorCode)
        }
        if (code == 429) {
            val serverMessage = body?.strAt("message").orEmpty()
            throw XlumiIdException(
                serverMessage.takeIf { it.any { ch -> ch in '\u4e00'..'\u9fff' } }
                    ?: "操作过于频繁，请稍后再试",
                errorCode,
            )
        }
        throw XlumiIdException(readable(body, errorCode, fallback), errorCode)
    }

    /** 服务端消息优先；英文错误码翻成中文，别把原始串丢给界面。 */
    private fun readable(body: JsonObject?, code: String, fallback: String): String {
        val serverMessage = body?.strAt("message").orEmpty()
        val hasChinese = serverMessage.any { it in '\u4e00'..'\u9fff' }
        if (hasChinese) return serverMessage
        return when (code) {
            "INVALID_EMAIL_OR_PASSWORD", "INVALID_USERNAME_OR_PASSWORD" -> "账号或密码不正确"
            "EMAIL_NOT_VERIFIED" -> "邮箱还没有验证，请先在 xLumi ID 里完成邮箱验证"
            "INVALID_OTP", "OTP_EXPIRED", "INVALID_CODE" -> "验证码不正确或已过期"
            "TOO_MANY_ATTEMPTS" -> "尝试次数过多，请稍后再试"
            "INVALID_TWO_FACTOR_COOKIE", "INVALID_TWO_FACTOR_CODE" -> "两步验证码不正确"
            "USERNAME_IS_ALREADY_TAKEN" -> "该用户名已被占用"
            "INVALID_USERNAME" -> "用户名不合法"
            "" -> fallback
            else -> fallback
        }
    }

    private fun resolve(base: String, location: String): String =
        base.toHttpUrlOrNull()?.resolve(location)?.toString() ?: location

    private fun onIdp(url: String): Boolean =
        url.toHttpUrlOrNull()?.host == idpBase.toHttpUrlOrNull()?.host

    private fun ticketOf(url: String): String? =
        fragmentValue(url, "oidc_ticket")

    private fun errorOf(url: String): String? =
        fragmentValue(url, "oidc_error")?.let(::explainOidcError)

    private fun fragmentValue(url: String, key: String): String? {
        val fragment = url.toHttpUrlOrNull()?.fragment ?: return null
        val prefix = "$key="
        if (!fragment.contains(prefix)) return null
        return fragment.substringAfter(prefix).substringBefore("&").takeIf { it.isNotEmpty() }
    }

    private fun explainOidcError(raw: String): String = when (raw) {
        "access_denied" -> "该 xLumi 账号没有获得 ETScaper 的访问权限，请联系管理员开通"
        "invalid_or_expired_state" -> "验证会话已过期，请重新登录"
        "missing_code_or_state" -> "授权回跳不完整，请重试"
        "missing_oidc_tokens" -> "身份中心没有返回有效凭据，请重试"
        "missing_sub" -> "身份中心没有返回账号标识，请联系管理员确认账号状态"
        else -> "授权没有完成，请重试"
    }

    companion object {
        const val IDP_BASE = "https://id.xlumi.cn"
        private const val DEFAULT_SCOPE = "openid profile email"
        private const val MAX_HOPS = 12
        private const val USER_AGENT = "ETScaper-Android/0.2"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
