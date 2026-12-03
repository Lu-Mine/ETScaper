package cn.xlumi.etscaper.data.local

import android.content.Context
import cn.xlumi.etscaper.core.model.AutoOutcome
import cn.xlumi.etscaper.core.model.Homework
import cn.xlumi.etscaper.core.model.Paper
import cn.xlumi.etscaper.core.model.Profile
import cn.xlumi.etscaper.core.model.TaskKind
import cn.xlumi.etscaper.core.model.TaskRecord
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 本地持久化：账号档案、作业缓存、解析结果、任务账本、密文凭据。
 *
 * ANDROID.md §3.4 列的是 Room 表。这里用 app 私有目录下的 JSON 文件承载同样的
 * 逻辑表（profiles / homework_cache / parsed_papers / tasks / oauth_state），
 * 少一层 KSP 注解处理与 schema 迁移；换 Room 只需替换本类，接口不变。
 */
class LocalStore(context: Context) {

    private val json = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val root: File = File(context.filesDir, "etscaper").apply { mkdirs() }
    private val homeworksDir = File(root, "homework_cache").apply { mkdirs() }
    private val papersDir = File(root, "parsed_papers").apply { mkdirs() }
    private val tasksDir = File(root, "tasks").apply { mkdirs() }
    private val profilesFile = File(root, "profiles.json")
    private val stateFile = File(root, "state.json")
    private val vaultFile = File(root, "vault.json")

    @Serializable
    private data class AppState(val activeProfileId: String = "")

    // -----------------------------------------------------------------------
    // 档案
    // -----------------------------------------------------------------------

    fun profiles(): List<Profile> = readJson(profilesFile) { text ->
        json.decodeFromString(ListSerializer(Profile.serializer()), text)
    } ?: emptyList()

    fun saveProfile(profile: Profile) {
        val current = profiles().toMutableList()
        val index = current.indexOfFirst { it.id == profile.id }
        if (index >= 0) current[index] = profile else current.add(profile)
        writeJson(profilesFile, json.encodeToString(ListSerializer(Profile.serializer()), current))
    }

    fun deleteProfile(id: String) {
        val current = profiles().filterNot { it.id == id }
        writeJson(profilesFile, json.encodeToString(ListSerializer(Profile.serializer()), current))
        File(homeworksDir, "$id.json").delete()
        File(papersDir, id).deleteRecursively()
        File(tasksDir, id).deleteRecursively()
        vaultRemove("ets:$id")
        vaultRemove("hosted:$id")
        if (activeProfileId() == id) setActiveProfile("")
    }

    fun activeProfileId(): String = readJson(stateFile) { text ->
        json.decodeFromString(AppState.serializer(), text)
    }?.activeProfileId.orEmpty()

    fun setActiveProfile(id: String) {
        writeJson(stateFile, json.encodeToString(AppState.serializer(), AppState(activeProfileId = id)))
    }

    fun activeProfile(): Profile? = profiles().firstOrNull { it.id == activeProfileId() }

    // -----------------------------------------------------------------------
    // 凭据（密文进 vault.json，密钥在 Keystore）
    // -----------------------------------------------------------------------

    fun saveSecret(key: String, plain: String) {
        val map = loadVault().toMutableMap()
        map[key] = SecretVault.seal(plain)
        writeJson(vaultFile, json.encodeToString(MAP_SERIALIZER, map))
    }

    fun readSecret(key: String): String? = loadVault()[key]?.let { SecretVault.open(it) }

    private fun vaultRemove(key: String) {
        val map = loadVault().toMutableMap()
        if (map.remove(key) != null) {
            writeJson(vaultFile, json.encodeToString(MAP_SERIALIZER, map))
        }
    }

    private fun loadVault(): Map<String, String> = readJson(vaultFile) { text ->
        json.decodeFromString(MAP_SERIALIZER, text)
    } ?: emptyMap()

    // -----------------------------------------------------------------------
    // 作业缓存
    // -----------------------------------------------------------------------

    fun cachedHomeworks(profileId: String): List<Homework>? =
        readJson(File(homeworksDir, "$profileId.json")) { text ->
            json.decodeFromString(ListSerializer(Homework.serializer()), text)
        }

    fun cacheHomeworks(profileId: String, homeworks: List<Homework>) {
        writeJson(
            File(homeworksDir, "$profileId.json"),
            json.encodeToString(ListSerializer(Homework.serializer()), homeworks),
        )
    }

    // -----------------------------------------------------------------------
    // 解析结果（按 homeworkId + fingerprint 复用）
    // -----------------------------------------------------------------------

    fun parsedPaper(profileId: String, homeworkId: String, fingerprint: String): Paper? =
        readJson(paperFile(profileId, homeworkId, fingerprint)) { text ->
            json.decodeFromString(Paper.serializer(), text)
        }

    fun saveParsedPaper(profileId: String, homeworkId: String, fingerprint: String, paper: Paper) {
        writeJson(paperFile(profileId, homeworkId, fingerprint), json.encodeToString(Paper.serializer(), paper))
    }

    private fun paperFile(profileId: String, homeworkId: String, fingerprint: String): File =
        File(File(papersDir, profileId).apply { mkdirs() }, "${homeworkId}_$fingerprint.json")

    // -----------------------------------------------------------------------
    // 任务账本
    // -----------------------------------------------------------------------

    fun tasks(profileId: String): List<TaskRecord> {
        val dir = File(tasksDir, profileId)
        if (!dir.exists()) return emptyList()
        return dir.listFiles { file -> file.name.endsWith(".json") }
            ?.mapNotNull { file -> readJson(file) { text -> json.decodeFromString(TaskRecord.serializer(), text) } }
            ?.sortedByDescending { it.startedAt }
            ?: emptyList()
    }

    fun saveTask(record: TaskRecord) {
        val dir = File(tasksDir, record.profileId).apply { mkdirs() }
        writeJson(File(dir, "${record.id}.json"), json.encodeToString(TaskRecord.serializer(), record))
    }

    fun task(profileId: String, taskId: String): TaskRecord? =
        readJson(File(File(tasksDir, profileId), "$taskId.json")) { text ->
            json.decodeFromString(TaskRecord.serializer(), text)
        }

    /** 解析/自动完成的 TXT 导出（UTF-8 BOM 由调用方补）。 */
    fun exportText(record: TaskRecord): String {
        val builder = StringBuilder()
        builder.appendLine("ETScaper 导出 · ${record.homeworkName}")
        builder.appendLine("作业 ID：${record.homeworkId}　形态：${if (record.kind == TaskKind.PARSE) "解析" else "自动完成"}")
        builder.appendLine(
            "开始：${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).format(Date(record.startedAt))}",
        )
        builder.appendLine(record.summary)
        builder.appendLine()
        if (record.kind == TaskKind.PARSE) {
            record.questions.forEachIndexed { index, question ->
                builder.appendLine("${index + 1}. [${question.sectionCaption}] ${question.typeName}  ${question.point} 分")
                if (question.questionText.isNotEmpty()) builder.appendLine("   题干：${question.questionText}")
                if (question.options.isNotEmpty()) builder.appendLine("   选项：${question.options.joinToString("  ")}")
                if (question.answers.isNotEmpty()) builder.appendLine("   答案：${question.answers.joinToString(" / ")}")
                builder.appendLine()
            }
        } else {
            builder.appendLine("最终分：${record.finalScore ?: 0.0} / ${record.paperTotal}")
            record.submissions.forEachIndexed { index, row ->
                builder.appendLine(
                    "${index + 1}. ${row.entityId}#${row.syncOrder}  满分 ${row.point}  ISE ${row.ise}  计入 ${row.awarded}",
                )
            }
        }
        return builder.toString()
    }

    fun autoOutcome(record: TaskRecord): AutoOutcome = AutoOutcome(
        finalScore = record.finalScore ?: 0.0,
        officialScore = record.officialScore,
        paperTotal = record.paperTotal,
        synced = record.syncedCount,
        total = record.totalCount,
        cancelled = record.cancelled,
        submissions = record.submissions,
        message = record.summary,
    )

    // -----------------------------------------------------------------------
    // 读写
    // -----------------------------------------------------------------------

    private fun <T> readJson(file: File, decode: (String) -> T): T? {
        if (!file.exists()) return null
        return runCatching { decode(file.readText(Charsets.UTF_8)) }.getOrNull()
    }

    private fun writeJson(file: File, text: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (file.exists()) file.delete()
        tmp.renameTo(file)
    }

    private companion object {
        val MAP_SERIALIZER = MapSerializer(String.serializer(), String.serializer())
    }
}
