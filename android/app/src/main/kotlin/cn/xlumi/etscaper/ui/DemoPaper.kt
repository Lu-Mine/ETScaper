package cn.xlumi.etscaper.ui

import java.io.File

/**
 * 离线示例卷：三段合成资源包（朗读 / 听选 / 问答），只用于在没有 ETS 账号时
 * 把「解析 → 题型分组 → 对账」这条只读链路在真机上跑通。
 *
 * 内容是自己编的，不是官方资源包，也没有任何账号数据。目录结构与云端资源包一致
 * （每包一个子目录，包内平铺 content.json / info.json）。
 */
object DemoPaper {

    data class Package(val name: String, val files: Map<String, String>)

    val packages: List<Package> = listOf(
        Package(
            name = "paper_00",
            files = mapOf(
                "content.json" to
                    """{"structure_type":"collector.read","info":{"stid":"900001","value":"The library closes at six on weekdays."}}""",
                "info.json" to """[{"code_id":"st1","code_value":"900001"}]""",
            ),
        ),
        Package(
            name = "paper_01",
            files = mapOf(
                // 两个小题：选择题题干官方只有 ets_thN 占位符，界面上应落成选项
                "content.json" to
                    """{"structure_type":"collector.choose","info":{"stid":"900002","xtlist":[""" +
                    """{"xt_nr":"ets_th1","answer":"B","xxlist":[{"xx_mc":"A","xx_nr":"He missed the bus."},{"xx_mc":"B","xx_nr":"He woke up late."}]},""" +
                    """{"xt_nr":"ets_th2","answer":"C","xxlist":[{"xx_mc":"A","xx_nr":"At the gym."},{"xx_mc":"C","xx_nr":"At the library."}]}""" +
                    """]}}""",
                "info.json" to """[{"code_id":"st2","code_value":"900002"}]""",
            ),
        ),
        Package(
            name = "paper_02",
            files = mapOf(
                "content.json" to
                    """{"structure_type":"collector.role","info":{"stid":"900003","question":[""" +
                    """{"ask":"ets_th1 What does the speaker suggest?","askaudio":"q1.mp3","std":[{"value":"She suggests taking a walk after dinner."}]},""" +
                    """{"ask":"ets_th2 Why does the man look tired?","askaudio":"q2.mp3","std":[{"value":"He stayed up finishing his report."}]}""" +
                    """]}}""",
                "info.json" to """[{"code_id":"st3","code_value":"900003"}]""",
            ),
        ),
    )

    /** 把示例包落到 cacheDir，返回父目录（与 parsePaperDir 的契约一致）。 */
    fun materialize(root: File): File {
        val target = File(root, "demo-paper")
        packages.forEach { pkg ->
            val dir = File(target, pkg.name)
            dir.mkdirs()
            pkg.files.forEach { (name, content) ->
                File(dir, name).writeText(content, Charsets.UTF_8)
            }
        }
        return target
    }
}
