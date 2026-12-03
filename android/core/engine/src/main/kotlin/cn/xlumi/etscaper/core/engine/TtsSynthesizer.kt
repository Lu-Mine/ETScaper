package cn.xlumi.etscaper.core.engine

/**
 * 语音合成的可替换点。
 *
 * 分数靠 `sync-v2` 的 ISE 直接报，音频只需要是官方能解码的 MP3 —— 所以真实合成失败
 * 一律回退 [AutoCompleteEngine.SILENT_MP3_STUB]（36 字节静音帧），提交链路不受影响。
 * 这就是 ANDROID.md §3.3 的降级策略。
 */
interface TtsSynthesizer {
    /** 实现名，写进任务摘要，方便判断这一轮到底用没用到真语音。 */
    val name: String

    /** 合成一段英文；失败返回 null（调用方回退静音帧），不抛异常。 */
    suspend fun synthesize(text: String): ByteArray?

    /** 本次任务的统计。 */
    fun stats(): TtsStats

    fun reset()
}

/** 合成统计，对应 tts.py 的 cache_stats / disabled_reason。 */
data class TtsStats(
    val requested: Int = 0,
    val synthesized: Int = 0,
    val cached: Int = 0,
    val failed: Int = 0,
    val skipped: Int = 0,
    val disabledReason: String = "",
) {
    val usable: Boolean get() = failed == 0 || synthesized + cached > 0
}

/** 永远不合成：直接让调用方用静音帧。默认实现，也是没网络时的兜底。 */
object SilentTts : TtsSynthesizer {
    override val name: String = "silent"

    override suspend fun synthesize(text: String): ByteArray? = null

    override fun stats(): TtsStats = TtsStats(skipped = 1, disabledReason = "本地模式默认静音帧")

    override fun reset() = Unit
}
