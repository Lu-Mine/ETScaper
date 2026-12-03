package cn.xlumi.etscaper.ui

import cn.xlumi.etscaper.core.model.ErrorMessages
import cn.xlumi.etscaper.data.remote.HostedAuthException
import cn.xlumi.etscaper.data.remote.XlumiIdException

/**
 * 界面层的错误说明入口：身份侧异常给出可操作的一句话，其它交给 [ErrorMessages]。
 *
 * 原则：界面上不出现异常类名、HTTP 状态码、路由名这类实现细节。
 */
object ErrorText {

    fun of(exc: Throwable): String = when (exc) {
        is HostedAuthException -> hosted(exc)
        is XlumiIdException -> identity(exc)
        else -> ErrorMessages.explain(exc)
    }

    private fun identity(exc: XlumiIdException): String {
        val message = ErrorMessages.clean(exc.message.orEmpty())
        return when {
            message.isNotEmpty() -> message
            exc.twoFactorRequired -> "该账号需要两步验证码"
            else -> "身份验证没有完成，请重试"
        }
    }

    private fun hosted(exc: HostedAuthException): String {
        val message = ErrorMessages.clean(exc.message.orEmpty())
        if (message.isNotEmpty()) return message
        return when {
            exc.needSms -> "e 听说要求短信验证：请填写收到的验证码后再次登录"
            exc.needOidc -> "请先完成 xLumi ID 验证"
            exc.statusCode == 403 -> "当前身份没有访问权限，请确认账号后重试"
            exc.statusCode == 404 -> "服务端接口不可用，请确认服务地址后重试"
            exc.statusCode >= 500 -> "托管服务暂时不可用，请稍后重试"
            else -> "登录没有完成，请重试"
        }
    }
}
