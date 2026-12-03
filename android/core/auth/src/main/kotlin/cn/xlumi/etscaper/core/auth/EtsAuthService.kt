package cn.xlumi.etscaper.core.auth

import cn.xlumi.etscaper.core.model.EcardAccount
import cn.xlumi.etscaper.core.model.EcardSelection
import cn.xlumi.etscaper.core.model.EtsException
import cn.xlumi.etscaper.core.model.Homework
import cn.xlumi.etscaper.core.model.HomeworkContent
import cn.xlumi.etscaper.core.model.HomeworkListPage
import cn.xlumi.etscaper.core.model.HomeworkStatus
import cn.xlumi.etscaper.core.model.TemplateRef
import cn.xlumi.etscaper.core.protocol.EtsClient
import cn.xlumi.etscaper.core.protocol.EtsConfig
import cn.xlumi.etscaper.core.protocol.EtsSignature
import cn.xlumi.etscaper.core.protocol.arrOrEmpty
import cn.xlumi.etscaper.core.protocol.doubleAt
import cn.xlumi.etscaper.core.protocol.intAt
import cn.xlumi.etscaper.core.protocol.obj
import cn.xlumi.etscaper.core.protocol.objOrNull
import cn.xlumi.etscaper.core.protocol.objectEntries
import cn.xlumi.etscaper.core.protocol.str
import cn.xlumi.etscaper.core.protocol.strAt
import kotlinx.serialization.json.JsonObject
import java.security.SecureRandom

/** code=30014：设备需要绑定。 */
class DeviceBindRequiredException(
    message: String,
    val phone: String = "",
    val password: String = "",
    val deviceCode: String = "",
) : Exception(message)

/** code=60001：需要短信验证码。 */
class SmsVerificationRequiredException(
    message: String,
    val phone: String = "",
    val password: String = "",
    val deviceCode: String = "",
) : Exception(message)

/**
 * 登录、设备绑定、父账户、作业列表（对应 auth.py 全文）。
 *
 * 与 Python 的差别只有并发形态：Python 用 RLock 保护 token 刷新与 session 落盘，
 * Kotlin 侧由 [TokenLock] 负责，engine 每次拿 token 都在锁内。
 */
class EtsAuthService(
    private val client: EtsClient,
    private val random: SecureRandom = SecureRandom(),
) {

    // -----------------------------------------------------------------------
    // 设备机器码
    // -----------------------------------------------------------------------

    /** data_md5|mac_md5，各取 md5 的 [8:24]。 */
    fun generateDeviceCode(): String {
        val dataMd5 = EtsSignature.md5Hex(randomHex(16)).substring(8, 24)
        val macMd5 = EtsSignature.md5Hex(randomHex(16)).substring(8, 24)
        return "$dataMd5|$macMd5"
    }

    private fun randomHex(length: Int): String {
        val hex = "0123456789ABCDEF"
        return buildString(length) { repeat(length) { append(hex[random.nextInt(hex.length)]) } }
    }

    // -----------------------------------------------------------------------
    // 登录 / 绑定
    // -----------------------------------------------------------------------

    /** code/send-user-exist：发送设备绑定短信验证码。 */
    fun sendBindCode(phone: String) {
        client.post(
            "code/send-user-exist",
            EtsSignature.paramsOf(
                "sn" to EtsConfig.SN,
                "phone" to phone,
                "email" to "",
                "class_id" to "1",
                "use" to "3",
                "system" to EtsConfig.SYSTEM,
                "global_client_version" to "",
                "sign_response" to 1,
            ),
        )
    }

    /** POST /user/login，返回 token；30014/30008 由调用方按 message 判断。 */
    fun login(phone: String, password: String, deviceCode: String): String {
        val body = client.post(
            "user/login",
            EtsSignature.paramsOf(
                "sn" to EtsConfig.SN,
                "phone" to phone,
                "password" to password,
                "device_code" to deviceCode,
                "device_name" to EtsConfig.DEVICE_NAME,
                "version" to EtsConfig.VERSION_LOGIN,
                "local_ip" to EtsConfig.LOCAL_IP,
                "system" to EtsConfig.SYSTEM,
                "global_client_version" to EtsConfig.GLOBAL_CLIENT_VERSION,
                "sign_response" to 1,
            ),
        )
        val token = body.strAt("token")
        if (token.isEmpty()) throw EtsException("登录失败：响应里没有 token", EtsException.Kind.AUTH)
        return token
    }

    /** POST /user/rebind-code：设备绑定，成功后直接返回新 token。 */
    fun bindDevice(
        phone: String,
        password: String,
        deviceCode: String,
        code: String = "0",
    ): String {
        val body = client.post(
            "user/rebind-code",
            EtsSignature.paramsOf(
                "sn" to EtsConfig.SN,
                "phone" to phone,
                "email" to "",
                "password" to password,
                "code" to code,
                "version" to EtsConfig.VERSION_REBIND,
                "device_name" to EtsConfig.REBIND_DEVICE_NAME,
                "device_code" to deviceCode,
                "local_ip" to EtsConfig.LOCAL_IP,
                "system" to EtsConfig.SYSTEM,
                "global_client_version" to EtsConfig.GLOBAL_CLIENT_VERSION,
                "sign_response" to 1,
            ),
        )
        val token = body.strAt("token")
        if (token.isEmpty()) throw EtsException("设备绑定成功但响应里没有 token", EtsException.Kind.AUTH)
        return token
    }

    /** POST /user/rebind-code（只带 token）刷新登录态，失败返回 null。 */
    fun refreshToken(oldToken: String): String? = runCatching {
        val body = client.post(
            "user/rebind-code",
            EtsSignature.paramsOf(
                "token" to oldToken,
                "version" to EtsConfig.VERSION_REBIND,
                "system" to EtsConfig.SYSTEM,
            ),
        )
        body.strAt("token").ifEmpty { null }
    }.getOrNull()

    /**
     * 登录，必要时自动走设备绑定。
     *
     * 30014 → 尝试 bindDevice(code="0")；60001 → 抛 SmsVerificationRequired，
     * 需要用户提供 smsCode 再调一次。
     */
    fun loginWithFallback(
        phone: String,
        password: String,
        deviceCode: String,
        smsCode: String? = null,
    ): String {
        try {
            return login(phone, password, deviceCode)
        } catch (exc: Exception) {
            if (exc is DeviceBindRequiredException) {
                // 直接重试绑定
            } else {
                val message = exc.message.orEmpty()
                if ("30014" !in message && "绑定" !in message) throw exc
            }
        }
        try {
            return bindDevice(phone, password, deviceCode, smsCode ?: "0")
        } catch (exc: Exception) {
            val message = exc.message.orEmpty()
            if ("60001" in message || "验证码" in message) {
                throw SmsVerificationRequiredException(
                    "该账号需要在畅言/e听说官方端完成一次设备绑定短信验证",
                    phone = phone,
                    password = password,
                    deviceCode = deviceCode,
                )
            }
            throw exc
        }
    }

    // -----------------------------------------------------------------------
    // 父账户（ecard）
    // -----------------------------------------------------------------------

    fun getEcardSelection(token: String, preferredAccountId: String? = null): EcardSelection {
        val body = client.post(
            "m/ecard/list",
            EtsSignature.paramsOf(
                "sn" to EtsConfig.SN,
                "token" to token,
                "version" to EtsConfig.VERSION_LOGIN,
                "system" to EtsConfig.SYSTEM,
                "global_client_version" to EtsConfig.GLOBAL_CLIENT_VERSION,
                "sign_response" to 1,
            ),
        )
        val accounts = body.objectEntries().map { (key, raw) -> parseAccount(key, raw) }
        if (accounts.isEmpty()) {
            throw EtsException("未找到任何 e 听说账号信息（ecard/list 为空）", EtsException.Kind.AUTH)
        }
        val selected = preferredAccountId
            ?.let { preferred -> accounts.firstOrNull { it.id == preferred && it.isValid } }
            ?: accounts.firstOrNull { it.isValid }
            ?: accounts.first()
        if (selected.parentId.isEmpty()) throw EtsException("账户信息里缺少 parent_id", EtsException.Kind.AUTH)
        return EcardSelection(
            parentAccountId = selected.parentId,
            selected = selected,
            accounts = accounts,
        )
    }

    private fun parseAccount(key: String, raw: JsonObject): EcardAccount = EcardAccount(
        key = key,
        id = raw.strAt("id"),
        parentId = raw.strAt("parent_id"),
        userAccountId = raw.strAt("user_account_id"),
        name = raw.strAt("name"),
        grade = raw.strAt("grade"),
        status = raw.strAt("status"),
        mobileStatus = raw.strAt("mobile_status"),
        outOfDate = raw.strAt("out_of_date"),
        classId = raw.strAt("class_id"),
        className = raw.strAt("class_name"),
        machineCodeStatus = raw.strAt("machine_code_status"),
    )

    // -----------------------------------------------------------------------
    // 作业列表
    // -----------------------------------------------------------------------

    /**
     * POST /g/homework/list。
     *
     * 每一项都带 struct.template（官方逐题分值包）、total_point（卷面总分）与
     * engine_area（考试地区）——这三个字段是分值与题型的权威来源，别去
     * m/homework/struct 找模板。
     */
    fun getHomeworkList(
        token: String,
        parentAccountId: String,
        status: HomeworkStatus = HomeworkStatus.CURRENT,
    ): HomeworkListPage {
        val body = client.post(
            "g/homework/list",
            EtsSignature.paramsOf(
                "sn" to EtsConfig.SN,
                "token" to token,
                "parent_account_id" to parentAccountId,
                "limit" to "0",
                "status" to status.code,
                "offset" to "0",
                "max_end_time" to "",
                "max_homework_id" to "",
                "min_end_time" to "",
                "min_homework_id" to "",
                "get_to_do_count" to 1,
                "show_old_homework" to 1,
                "parent_homework_id" to "",
                "get_all_count" to 1,
                "check_pass" to 1,
                "get_to_overtime_count" to 1,
                "version" to EtsConfig.VERSION_LOGIN,
                "system" to EtsConfig.SYSTEM,
                "global_client_version" to EtsConfig.GLOBAL_CLIENT_VERSION,
                "sign_response" to 1,
            ),
        )
        val baseUrl = body.strAt("base_url").ifEmpty { EtsConfig.CDN_BASE_URL }
        val homeworks = body["data"].arrOrEmpty().mapNotNull { element ->
            element.objOrNull()?.let { parseHomework(it, status.code) }
        }
        return HomeworkListPage(baseUrl = baseUrl, homeworks = homeworks)
    }

    private fun parseHomework(item: JsonObject, fallbackStatus: String): Homework {
        val struct = item.obj("struct")
        val contents = struct["contents"].arrOrEmpty().mapNotNull { contentElement ->
            contentElement.objOrNull()?.let { content ->
                HomeworkContent(
                    groupName = content.strAt("group_name"),
                    url = content.strAt("url"),
                    realId = content.strAt("real_id").ifEmpty { content.strAt("entity_id") },
                    codeId = content.strAt("code_id"),
                    firstTypeName = content.strAt("first_type_name"),
                )
            }
        }
        val template = struct.obj("template")
        val pointElement = item["point"]
        return Homework(
            id = item.strAt("id"),
            name = item.strAt("name").ifEmpty { "未命名作业" },
            contents = contents,
            setType = item.intAt("set_type"),
            pk = item.intAt("pk"),
            resourceId = item.strAt("resource_id"),
            setId = item.strAt("set_id"),
            totalScore = item.doubleAt("total_score"),
            point = if (pointElement == null) null else item.doubleAt("point"),
            useTime = item.intAt("use_time"),
            status = item.strAt("status").ifEmpty { fallbackStatus },
            endTime = item.strAt("end_time"),
            startTime = item.strAt("start_time").ifEmpty { item.strAt("begin_time") }
                .ifEmpty { item.strAt("create_time") }
                .ifEmpty { item.strAt("publish_time") },
            template = TemplateRef(
                url = template.strAt("url"),
                size = template["size"].str().toLongOrNull() ?: 0L,
                id = template.strAt("id"),
            ),
            totalPoint = item.doubleAt("total_point"),
            engineArea = item.strAt("engine_area"),
        )
    }
}
