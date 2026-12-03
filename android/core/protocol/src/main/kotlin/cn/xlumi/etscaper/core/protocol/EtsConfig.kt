package cn.xlumi.etscaper.core.protocol

/** 与官方客户端保持一致的固定常量（见 Tech.md §二 与 API_DOC.md 第二章）。 */
object EtsConfig {
    const val API_BASE_URL = "https://api.ets100.com"
    const val CDN_BASE_URL = "https://cdn.subject.ets100.com"

    /** 客户端 pid，参与签名。 */
    const val PID = "grlx"

    const val SN = "test"
    const val SYSTEM = "4"
    const val GLOBAL_CLIENT_VERSION = "5.4.5"
    const val LOCAL_IP = "127.0.0.1"
    const val DEVICE_NAME = "DESKTOP"
    const val REBIND_DEVICE_NAME = "1337"

    /** user/login 用的 version。 */
    const val VERSION_LOGIN = "3"

    /** user/rebind-code 用的 version。 */
    const val VERSION_REBIND = "2"

    const val TIMEOUT_SECONDS = 30L
    const val DOWNLOAD_TIMEOUT_SECONDS = 120L

    /** 加密包在 zip 之后额外挂的签名块长度。 */
    const val ZIP_FOOTER_SIZE = 336

    /** 解析只读 json，素材（mp3/mp4/jpg）一律跳过。 */
    val KEEP_EXTS = listOf(".json")

    /** CDN 证书签发给的是 default.chinanetcenter.com，只对这两个 host 放开校验。 */
    val ALLOWED_HOSTS = setOf("cdn.subject.ets100.com", "api.ets100.com")
}
