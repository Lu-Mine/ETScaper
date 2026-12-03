package cn.xlumi.etscaper.core.model

import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

/**
 * 把异常翻成用户能读、能照做的一句话。
 *
 * 界面上不出现异常类名、HTTP 状态码、路由名、协议错误码这类实现细节；业务侧本来就
 * 说明化的文案（账号或密码不对、需要短信验证码）保留，只剥掉技术包装。
 */
object ErrorMessages {

    /** 结尾的协议错误码，例如「密码错误 (30013)」「登录态已失效（20004）」。 */
    private val CODE_SUFFIX = Regex("\\s*[（(]\\s*-?\\d{2,6}\\s*[)）]\\s*$")

    /** 开头的接口路由，例如「user/login 失败：」。 */
    private val ROUTE_PREFIX = Regex("^[A-Za-z0-9_./-]+\\s*失败\\s*[：:]\\s*")

    fun explain(exc: Throwable): String {
        val raw = exc.message.orEmpty()
        return when (exc) {
            is LoginRequiredException -> clean(raw).ifEmpty { "登录状态已失效，请重新登录" }
            is TaskCancelledException -> clean(raw).ifEmpty { "任务已终止" }
            is EtsException -> when (exc.kind) {
                EtsException.Kind.BUSINESS, EtsException.Kind.AUTH ->
                    clean(raw).ifEmpty { "操作没有完成，请重试" }
                EtsException.Kind.CONFIG ->
                    clean(raw).ifEmpty { "本地配置不完整，无法发起请求" }
                EtsException.Kind.CANCELLED -> "任务已终止"
                EtsException.Kind.NETWORK -> network(exc)
            }
            else -> network(exc)
        }
    }

    /** 业务文案：去掉技术包装，保留人能看懂的部分。 */
    fun clean(message: String): String =
        message
            .replace(ROUTE_PREFIX, "")
            .replace(CODE_SUFFIX, "")
            .trim()

    private fun network(exc: Throwable): String {
        val chain = generateSequence(exc) { it.cause }.take(4).toList()
        return when {
            chain.any { it is UnknownHostException } -> "无法解析服务器地址，请检查网络连接后重试"
            chain.any { it is SocketTimeoutException } -> "连接超时，请稍后重试"
            chain.any { it is SSLException } -> "安全连接建立失败，请检查系统时间或代理设置"
            chain.any { it is ConnectException } -> "无法连接服务器，请检查网络连接后重试"
            chain.any { it is InterruptedIOException } -> "连接被中断，请重试"
            chain.any { it is IOException } -> "网络连接中断，请重试"
            else -> "操作没有完成，请稍后重试"
        }
    }
}
