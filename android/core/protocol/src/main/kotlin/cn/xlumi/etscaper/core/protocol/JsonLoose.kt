package cn.xlumi.etscaper.core.protocol

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * org.json 宽松语义的 Kotlin 对齐层（见 Tech.md §2.6）。
 *
 * 官方响应里数字有时是 "3" 这样的字符串，有时是 3.0 这样的浮点；Kotlin 强类型
 * 直接取会炸，所以统一走这几个扩展函数，缺省返回传入的默认值。
 */

fun JsonElement?.objOrNull(): JsonObject? = this as? JsonObject

fun JsonElement?.objOrEmpty(): JsonObject = this as? JsonObject ?: JsonObject(emptyMap())

fun JsonElement?.arrOrEmpty(): JsonArray = this as? JsonArray ?: JsonArray(emptyList())

fun JsonElement?.str(default: String = ""): String = when (this) {
    null, JsonNull -> default
    is JsonPrimitive -> if (isString) content else content
    else -> default
}

fun JsonElement?.intOr(default: Int = 0): Int = when (this) {
    null, JsonNull -> default
    is JsonPrimitive -> content.toIntOrNull()
        ?: content.toDoubleOrNull()?.toInt()
        ?: default
    else -> default
}

fun JsonElement?.longOr(default: Long = 0L): Long = when (this) {
    null, JsonNull -> default
    is JsonPrimitive -> content.toLongOrNull()
        ?: content.toDoubleOrNull()?.toLong()
        ?: default
    else -> default
}

fun JsonElement?.doubleOr(default: Double = 0.0): Double = when (this) {
    null, JsonNull -> default
    is JsonPrimitive -> content.toDoubleOrNull()
        ?: content.toIntOrNull()?.toDouble()
        ?: default
    else -> default
}

fun JsonObject.obj(key: String): JsonObject = this[key].objOrEmpty()

fun JsonObject.arr(key: String): JsonArray = this[key].arrOrEmpty()

fun JsonObject.strAt(key: String, default: String = ""): String = this[key].str(default)

fun JsonObject.intAt(key: String, default: Int = 0): Int = this[key].intOr(default)

fun JsonObject.longAt(key: String, default: Long = 0L): Long = this[key].longOr(default)

fun JsonObject.doubleAt(key: String, default: Double = 0.0): Double = this[key].doubleOr(default)

/** 只保留值是 JsonObject 的成员，用于 ecard/list 这种「键是账号下标」的响应。 */
fun JsonObject.objectEntries(): List<Pair<String, JsonObject>> =
    entries.mapNotNull { (key, value) -> (value as? JsonObject)?.let { key to it } }
