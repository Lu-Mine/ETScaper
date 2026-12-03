package cn.xlumi.etscaper.data.remote

import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * 用两个本地 HTTP 服务模拟「站点 + IdP」，把原生登录的授权码流程跑一遍：
 * 授权端点 → 登录 → 授权确认 → 回调 → `#oidc_ticket=`。
 *
 * 这层不依赖 Android（纯 OkHttp），所以能在 JVM 单测里确定性地验证跳转与授权确认的判断。
 */
class XlumiIdFlowTest {

    private val servers = mutableListOf<FakeServer>()

    @After
    fun tearDown() {
        servers.forEach { it.close() }
    }

    @Test
    fun `密码登录后经授权确认拿到一次性凭据`() = runBlocking {
        var consented = false
        var signInBody = ""

        val idp = start { request ->
            when (request.path) {
                "/api/auth/sign-in/email" -> {
                    signInBody = request.body
                    Reply(
                        200,
                        """{"user":{"id":"u1","email":"me@example.com"}}""",
                        mapOf("Set-Cookie" to "better-auth.session_token=abc; Path=/; HttpOnly"),
                    )
                }
                "/api/auth/oauth2/consent" -> {
                    consented = true
                    Reply(
                        200,
                        """{"url":"$siteBase/api/auth/callback/xlumi?code=code-1&state=st-1"}""",
                    )
                }
                "/authorize" -> if (consented) {
                    Reply(302, "", mapOf("Location" to "$siteBase/api/auth/callback/xlumi?code=code-1&state=st-1"))
                } else {
                    Reply(200, "<html>consent</html>")
                }
                else -> Reply(404, "{}")
            }
        }

        val site = start { request ->
            when (request.path) {
                "/api/oidc/login" -> Reply(
                    302,
                    "",
                    mapOf(
                        "Location" to "http://127.0.0.1:${idp.port}/authorize" +
                            "?response_type=code&client_id=etscaper&scope=openid+profile+email&state=st-1",
                    ),
                )
                "/api/auth/callback/xlumi" -> Reply(302, "", mapOf("Location" to "$siteBase/#oidc_ticket=ticket-42"))
                else -> Reply(404, "{}")
            }
        }

        siteBase = "http://127.0.0.1:${site.port}"
        val flow = XlumiIdFlow(siteBase = siteBase, idpBase = "http://127.0.0.1:${idp.port}")

        flow.prepare()
        assertTrue("账号密码应该登录成功", flow.signInWithPassword("me@example.com", "pw-12345"))
        assertTrue("应该把账号发给 /sign-in/email：$signInBody", signInBody.contains("me@example.com"))

        assertEquals("ticket-42", flow.authorize())
        assertTrue("IdP 首屏要求授权确认，应该走了一次 consent", consented)
    }

    @Test
    fun `白名单拒绝时给出可读说明`() = runBlocking {
        val idp = start { request ->
            when (request.path) {
                "/api/auth/sign-in/email" -> Reply(200, """{"user":{"id":"u1"}}""")
                "/authorize" -> Reply(302, "", mapOf("Location" to "$siteBase/#oidc_error=access_denied"))
                else -> Reply(404, "{}")
            }
        }
        val site = start { request ->
            when (request.path) {
                "/api/oidc/login" -> Reply(
                    302,
                    "",
                    mapOf("Location" to "http://127.0.0.1:${idp.port}/authorize?client_id=etscaper"),
                )
                else -> Reply(404, "{}")
            }
        }

        siteBase = "http://127.0.0.1:${site.port}"
        val flow = XlumiIdFlow(siteBase = siteBase, idpBase = "http://127.0.0.1:${idp.port}")

        flow.prepare()
        flow.signInWithPassword("me@example.com", "pw-12345")

        val error = runCatching { flow.authorize() }.exceptionOrNull()
        assertTrue("应该是 xLumi 侧的失败：$error", error is XlumiIdException)
        assertTrue(
            "说明里要讲清是权限问题：${error?.message}",
            error?.message.orEmpty().contains("访问权限"),
        )
    }

    @Test
    fun `账号密码错误翻译成中文说明`() = runBlocking {
        val idp = start {
            Reply(
                401,
                """{"message":"Invalid email or password","code":"INVALID_EMAIL_OR_PASSWORD"}""",
            )
        }
        val site = start { request ->
            if (request.path == "/api/oidc/login") {
                Reply(302, "", mapOf("Location" to "http://127.0.0.1:${idp.port}/authorize?client_id=etscaper"))
            } else {
                Reply(404, "{}")
            }
        }

        siteBase = "http://127.0.0.1:${site.port}"
        val flow = XlumiIdFlow(siteBase = siteBase, idpBase = "http://127.0.0.1:${idp.port}")

        flow.prepare()
        val error = runCatching { flow.signInWithPassword("me@example.com", "bad") }.exceptionOrNull()
        assertEquals("账号或密码不正确", error?.message)
    }

    @Test
    fun `两步验证账号先要验证码`() = runBlocking {
        val idp = start {
            Reply(200, """{"twoFactorRedirect":true}""")
        }
        val site = start { request ->
            if (request.path == "/api/oidc/login") {
                Reply(302, "", mapOf("Location" to "http://127.0.0.1:${idp.port}/authorize?client_id=etscaper"))
            } else {
                Reply(404, "{}")
            }
        }

        siteBase = "http://127.0.0.1:${site.port}"
        val flow = XlumiIdFlow(siteBase = siteBase, idpBase = "http://127.0.0.1:${idp.port}")

        flow.prepare()
        assertEquals(
            "返回 false 表示还要一步验证码，界面据此切到验证码输入",
            false,
            flow.signInWithPassword("me@example.com", "pw-12345"),
        )
    }

    // -----------------------------------------------------------------------
    // 极简 HTTP 服务：够用来验证跳转链，不引第三方依赖
    // -----------------------------------------------------------------------

    private var siteBase: String = ""

    private class Request(val method: String, val path: String, val body: String)

    private class Reply(
        val code: Int,
        val body: String,
        val headers: Map<String, String> = emptyMap(),
    )

    private class FakeServer(private val handler: (Request) -> Reply) {
        private val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        private val worker: Thread

        val port: Int get() = socket.localPort

        init {
            worker = Thread {
                while (!socket.isClosed) {
                    val client = runCatching { socket.accept() }.getOrNull() ?: break
                    runCatching { serve(client) }
                }
            }.apply {
                isDaemon = true
                start()
            }
        }

        private fun serve(client: Socket) {
            client.use { connection ->
            val input = BufferedInputStream(connection.getInputStream())
            val head = ByteArrayOutputStream()
            var state = 0
            while (state < 4) {
                val byte = input.read()
                if (byte < 0) return
                head.write(byte)
                state = when {
                    byte == '\r'.code && (state == 0 || state == 2) -> state + 1
                    byte == '\n'.code && (state == 1 || state == 3) -> state + 1
                    else -> 0
                }
            }
            val lines = head.toString(Charsets.UTF_8.name()).split("\r\n")
            val parts = lines.first().split(" ")
            val method = parts.getOrElse(0) { "GET" }
            val path = parts.getOrElse(1) { "/" }.substringBefore('?')
            val length = lines
                .firstOrNull { it.lowercase().startsWith("content-length:") }
                ?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
            val body = if (length > 0) {
                val buffer = ByteArray(length)
                var read = 0
                while (read < length) {
                    val count = input.read(buffer, read, length - read)
                    if (count < 0) break
                    read += count
                }
                String(buffer, 0, read, Charsets.UTF_8)
            } else {
                ""
            }

            val reply = handler(Request(method, path, body))
            val payload = reply.body.toByteArray(Charsets.UTF_8)
            val headText = buildString {
                append("HTTP/1.1 ${reply.code} ${reason(reply.code)}\r\n")
                append("Content-Type: application/json; charset=utf-8\r\n")
                append("Content-Length: ${payload.size}\r\n")
                append("Connection: close\r\n")
                reply.headers.forEach { (name, value) -> append("$name: $value\r\n") }
                append("\r\n")
            }
                val out = connection.getOutputStream()
                out.write(headText.toByteArray(Charsets.UTF_8))
                out.write(payload)
                out.flush()
            }
        }

        private fun reason(code: Int): String = when (code) {
            200 -> "OK"
            302 -> "Found"
            401 -> "Unauthorized"
            404 -> "Not Found"
            else -> "OK"
        }

        fun close() {
            runCatching { socket.close() }
        }
    }

    private fun start(handler: (Request) -> Reply): FakeServer =
        FakeServer(handler).also { servers += it }
}
