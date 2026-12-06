package com.aliothmoon.maameow.data.resource

/** maa.plus 下发根级 tasks.json，落盘时换到 tasks/tasks.json，对应 WpfGui 的 CopyTasksJson；MaaCore 见到 tasks/ 目录就不再读根级文件 */
internal object TasksJsonLayout {

    private val GLOBAL_ROOT_TASKS_RE = Regex("""^global/([^/]+)/resource/tasks\.json$""")

    /** [relPath] 相对 resource/；是根级 tasks.json 时返回对应的 tasks/tasks.json，否则 null */
    fun nestedPath(relPath: String): String? {
        if (relPath == "tasks.json") return "tasks/tasks.json"
        val m = GLOBAL_ROOT_TASKS_RE.matchEntire(relPath) ?: return null
        return "global/${m.groupValues[1]}/resource/tasks/tasks.json"
    }
}
