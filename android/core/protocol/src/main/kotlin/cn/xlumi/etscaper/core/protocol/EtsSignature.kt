package cn.xlumi.etscaper.core.protocol

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.security.MessageDigest
import java.util.Base64

/**
 * 签名与响应解包（对应 client.py:110-183）。
 *
 * sign = md5(pid + str(timestamp) + base64(compact_json([{r, params}])) + secret)
 *
 * 紧凑 JSON 是硬要求：多一个空格、`1` 变成 `1.0`，签名立刻失效。所以这里不用
 * @Serializable 数据类，一律走 JsonElement 手工构造，精确控制数字类型。
 */
object EtsSignature {

    fun md5Hex(text: String): String = md5Hex(text.toByteArray(Charsets.UTF_8))

    fun md5Hex(data: ByteArray): String {
        val digest = MessageDigest.getInstance("MD5").digest(data)
        val out = StringBuilder(digest.size * 2)
        for (byte in digest) {
            val value = byte.toInt() and 0xFF
            out.append(HEX[value ushr 4]).append(HEX[value and 0x0F])
        }
        return out.toString()
    }

    fun base64NoWrap(data: ByteArray): String = Base64.getEncoder().encodeToString(data)

    fun base64DecodeLoose(text: String): String? = runCatching {
        val padded = text + "=".repeat((4 - text.length % 4) % 4)
        String(Base64.getMimeDecoder().decode(padded), Charsets.UTF_8).trim()
    }.getOrNull()

    /** 业务参数表 → JsonElement。Int/Long 输出整数，Double 输出小数（与 Python 一致）。 */
    fun paramsOf(vararg pairs: Pair<String, Any?>): Map<String, JsonElement> =
        pairs.associate { (key, value) -> key to toJson(value) }

    fun toJson(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is JsonElement -> value
        is String -> JsonPrimitive(value)
        is Boolean -> JsonPrimitive(value)
        is Int -> JsonPrimitive(value)
        is Long -> JsonPrimitive(value)
        is Double -> JsonPrimitive(value)
        is Float -> JsonPrimitive(value.toDouble())
        is Number -> JsonPrimitive(value.toDouble())
        is Map<*, *> -> buildJsonObject {
            value.forEach { (k, v) -> put(k.toString(), toJson(v)) }
        }
        is Iterable<*> -> buildJsonArray { value.forEach { add(toJson(it)) } }
        is Array<*> -> buildJsonArray { value.forEach { add(toJson(it)) } }
        else -> JsonPrimitive(value.toString())
    }

    /** 组装最终请求体：{"body":"<base64>","head":{...}}。 */
    fun buildPayload(
        route: String,
        params: Map<String, JsonElement>,
        secret: String,
        timestamp: Long = System.currentTimeMillis() / 1000,
    ): String {
        require(secret.isNotEmpty()) { "签名密钥为空" }
        val bodyJson = buildJsonArray {
            add(
                buildJsonObject {
                    put("r", route)
                    put("params", JsonObject(params))
                },
            )
        }.toString()
        val bodyB64 = base64NoWrap(bodyJson.toByteArray(Charsets.UTF_8))
        val sign = md5Hex(EtsConfig.PID + timestamp.toString() + bodyB64 + secret)
        val head = buildJsonObject {
            put("version", "1.0")
            put("sign", sign)
            put("pid", EtsConfig.PID)
            put("time", timestamp)
        }.toString()
        return """{"body":"$bodyB64","head":$head}"""
    }

    /** 响应可能是 [{...}]，取首元素（对齐 parse_json）。 */
    fun parseJson(text: String): JsonObject {
        val trimmed = text.trim()
        require(trimmed.isNotEmpty()) { "服务端返回空响应" }
        val root = JSON.parseToJsonElement(trimmed)
        return when (root) {
            is JsonArray -> root.firstOrNull() as? JsonObject ?: JsonObject(emptyMap())
            is JsonObject -> root
            else -> JsonObject(emptyMap())
        }
    }

    /**
     * 对齐 extract_body：body 可能是对象，也可能是 base64 字符串；解码后再判一次
     * 是对象还是数组（数组包成 {"data": [...]}）。
     */
    fun extractBody(obj: JsonObject): JsonObject {
        val body = obj["body"] ?: return obj
        if (body is JsonObject) return body
        if (body is JsonPrimitive && body.isString) {
            val text = body.content.trim()
            if (text.isEmpty()) return JsonObject(emptyMap())
            val candidates = listOfNotNull(base64DecodeLoose(text), text)
            for (candidate in candidates) {
                val trimmed = candidate.trim()
                if (trimmed.startsWith("{")) {
                    runCatching { JSON.parseToJsonElement(trimmed) as JsonObject }.getOrNull()?.let { return it }
                }
                if (trimmed.startsWith("[")) {
                    runCatching { JSON.parseToJsonElement(trimmed) as JsonArray }.getOrNull()?.let {
                        return buildJsonObject { put("data", it) }
                    }
                }
            }
        }
        return JsonObject(emptyMap())
    }

    val JSON: Json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
    }

    private val HEX = "0123456789abcdef".toCharArray()
}
