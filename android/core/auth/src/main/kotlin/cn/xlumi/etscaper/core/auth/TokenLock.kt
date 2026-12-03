package cn.xlumi.etscaper.core.auth

import cn.xlumi.etscaper.core.model.ErrorMessages
import cn.xlumi.etscaper.core.model.EtsException
import cn.xlumi.etscaper.core.model.LoginRequiredException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 当前会话：token + 父账户 + 重登所需凭据。对应 auth.py 的 AuthState。 */
data class EtsSession(
    val deviceCode: String = "",
    var token: String = "",
    var parentAccountId: String = "",
    var phone: String = "",
    var password: String = "",
    var selectedEcardId: String = "",
)

/**
 * token 锁（对应 auth.py 的 _TOKEN_LOCK）。
 *
 * 多个任务并行时共用一份登录态：刷新 token 必须在同一把锁里，否则两个协程同时
 * 重登会互相覆盖，后一个拿着作废的 token 去发请求。
 */
class TokenLock(private val auth: EtsAuthService) {

    private val mutex = Mutex()

    @Volatile
    private var session = EtsSession()

    val current: EtsSession get() = session

    /** 登录成功后把凭据塞进来。 */
    fun configure(
        deviceCode: String,
        phone: String,
        password: String,
        ecardId: String,
        token: String,
        parentAccountId: String,
    ) {
        session = EtsSession(
            deviceCode = deviceCode,
            token = token,
            parentAccountId = parentAccountId,
            phone = phone,
            password = password,
            selectedEcardId = ecardId,
        )
    }

    fun clear() {
        session = EtsSession(deviceCode = session.deviceCode)
    }

    /** 拿到可用 token；20004 时静默刷新一次，刷新失败再用保存的账密重登一次。 */
    suspend fun <T> withToken(block: suspend (String) -> T): T {
        val token = mutex.withLock { requireToken() }
        try {
            return block(token)
        } catch (exc: LoginRequiredException) {
            val fresh = mutex.withLock {
                val refreshed = auth.refreshToken(session.token) ?: reloginLocked()
                session.token = refreshed
                refreshed
            }
            return block(fresh)
        }
    }

    /** 必须在锁内调用。 */
    private fun reloginLocked(): String {
        if (session.phone.isEmpty() || session.password.isEmpty()) {
            throw LoginRequiredException("登录态已失效，需要重新输入 ETS 账号密码")
        }
        return try {
            auth.loginWithFallback(session.phone, session.password, session.deviceCode)
        } catch (exc: SmsVerificationRequiredException) {
            throw EtsException(
                "该账号需要短信验证码才能重新绑定设备，请在登录页重新登录",
                EtsException.Kind.AUTH,
                exc,
            )
        } catch (exc: Exception) {
            throw EtsException("重登失败：${ErrorMessages.explain(exc)}", EtsException.Kind.AUTH, exc)
        }
    }

    private fun requireToken(): String {
        if (session.token.isNotEmpty()) return session.token
        throw LoginRequiredException("尚未登录")
    }
}
