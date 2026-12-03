package cn.xlumi.etscaper.core.protocol

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 签名层的固定向量测试。
 *
 * 期望值由 backend/ets100/client.py 的 build_payload 用同一组参数算出，
 * timestamp 固定为 1731657600，避免每次请求都变。
 */
class EtsSignatureTest {

    private val expectedPayload =
        """{"body":"W3siciI6InVzZXIvbG9naW4iLCJwYXJhbXMiOnsic24iOiJ0ZXN0IiwicGhvbmUiOiIxODgwMDAwMDAxIiwicGFzc3dvcmQiOiJ4Iiwic2lnbl9yZXNwb25zZSI6MX19XQ==","head":{"version":"1.0","sign":"be13bc6c082bd910eda2e73ba26f2f2c","pid":"grlx","time":1731657600}}"""

    @Test
    fun `md5 hex matches python hashlib`() {
        assertEquals("900150983cd24fb0d6963f7d28e17f72", EtsSignature.md5Hex("abc"))
    }

    @Test
    fun `payload is byte identical to python build_payload`() {
        val params = EtsSignature.paramsOf(
            "sn" to "test",
            "phone" to "1880000001",
            "password" to "x",
            "sign_response" to 1,
        )
        val payload = EtsSignature.buildPayload(
            route = "user/login",
            params = params,
            secret = "test-secret",
            timestamp = 1731657600L,
        )
        assertEquals(expectedPayload, payload)
    }

    @Test
    fun `int stays int and does not become 1_0`() {
        // 签名的死穴：1 被输出成 1.0，base64 变了签名就失效
        val element = EtsSignature.toJson(1)
        assertEquals("1", element.toString())
        assertEquals("1.0", EtsSignature.toJson(1.0).toString())
    }

    @Test
    fun `extractBody unwraps base64 payload`() {
        val inner = """{"token":"abc123"}"""
        val encoded = EtsSignature.base64NoWrap(inner.toByteArray(Charsets.UTF_8))
        val root = EtsSignature.parseJson("""{"body":"$encoded","code":0}""")
        val body = EtsSignature.extractBody(root)
        assertEquals("abc123", body.strAt("token"))
    }

    @Test
    fun `extractBody accepts object body and array wrapper`() {
        val root = EtsSignature.parseJson("""[{"body":{"token":"xyz"},"code":0}]""")
        assertEquals("xyz", EtsSignature.extractBody(root).strAt("token"))
    }

    @Test
    fun `loose int parsing accepts string numbers`() {
        val root = EtsSignature.parseJson("""{"a":"3","b":3.0,"c":null}""")
        assertEquals(3, root["a"].intOr())
        assertEquals(3, root["b"].intOr())
        assertEquals(7, root["c"].intOr(7))
    }

    @Test
    fun `params of keeps key order for signature stability`() {
        val params = EtsSignature.paramsOf("b" to 1, "a" to 2)
        // associate 保留出现顺序；JSON 序列化后 b 在前
        assertEquals("""{"b":1,"a":2}""", JsonObject(params).toString())
    }

    @Test
    fun `json primitive string detection`() {
        val primitive = JsonPrimitive("hello")
        assertTrue(primitive.isString)
        assertNull(JsonObject(emptyMap())["missing"])
    }
}
