package cn.xlumi.etscaper

import android.app.Application
import android.content.Context
import cn.xlumi.etscaper.data.local.LocalRepository
import cn.xlumi.etscaper.data.local.LocalStore
import cn.xlumi.etscaper.data.remote.CookieStore
import cn.xlumi.etscaper.data.remote.RemoteRepository
import cn.xlumi.etscaper.data.remote.SessionIdStore
import cn.xlumi.etscaper.core.model.AppMode
import cn.xlumi.etscaper.core.model.EtsRepository
import java.io.File

/**
 * 手写 DI 容器（ANDROID.md §二：不引 Hilt，少一层注解处理与启动开销）。
 *
 * 两种形态共用同一套领域模型与 Compose 界面，只换 Repository 实现。
 */
class AppContainer(private val context: Context) {

    val store: LocalStore = LocalStore(context)

    /** 离线示例卷、解压临时文件都落这里。 */
    val cacheDir: File = context.cacheDir

    val localRepository: LocalRepository = LocalRepository(
        store = store,
        signingSecret = BuildConfig.ETS100_SECRET_KEY,
        workDir = File(context.cacheDir, "ets-work").apply { mkdirs() },
    )

    val remoteRepository: RemoteRepository = RemoteRepository(
        baseUrl = HOSTED_BASE_URL,
        cookieStore = PrefsCookieStore(context),
        sessionStore = PrefsSessionIdStore(context),
    )

    var mode: AppMode = AppMode.LOCAL
        private set

    fun switchMode(next: AppMode) {
        mode = next
    }

    fun repository(): EtsRepository = if (mode == AppMode.LOCAL) localRepository else remoteRepository

    /** 启动时把已保存的本地档案挂回 Repository（不发网络请求）。 */
    fun bootstrap() {
        localRepository.attachProfile(store.activeProfile())
    }

    companion object {
        const val HOSTED_BASE_URL = "https://ets.xlumi.cn"
    }
}

/** 托管模式的会话 Cookie 落 SharedPreferences，重启不用重新登录。 */
class PrefsCookieStore(context: Context) : CookieStore {

    private val prefs = context.getSharedPreferences("etscaper.cookies", Context.MODE_PRIVATE)

    override fun load(): List<String> = prefs.getString(KEY, "")?.split("\n")?.filter { it.isNotBlank() } ?: emptyList()

    override fun save(cookies: List<String>) {
        prefs.edit().putString(KEY, cookies.joinToString("\n")).apply()
    }

    private companion object {
        const val KEY = "cookies"
    }
}

/** 会话标识同样落盘：服务端按 sid 认会话，重启 App 后不用重新验证身份。 */
class PrefsSessionIdStore(context: Context) : SessionIdStore {

    private val prefs = context.getSharedPreferences("etscaper.session", Context.MODE_PRIVATE)

    override fun load(): String = prefs.getString(KEY, "").orEmpty()

    override fun save(id: String) {
        prefs.edit().putString(KEY, id).apply()
    }

    private companion object {
        const val KEY = "session_id"
    }
}

class EtsApplication : Application() {

    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this).also { it.bootstrap() }
    }
}
