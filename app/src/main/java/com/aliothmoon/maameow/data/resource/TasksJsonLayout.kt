package com.aliothmoon.maameow.data.resource

/** MaaCore 按 tasks/tasks.json 读取；资源更新包与 maa.plus 下发的根级 tasks.json 统一在这里换路径 */
internal object TasksJsonLayout {

    private val GLOBAL_ROOT_TASKS_RE = Regex("""^global/([^/]+)/resource/tasks\.json$""")

    /** [relPath] 相对 resource/；是根级 tasks.json 时返回对应的 tasks/tasks.json，否则 null */
    fun nestedPath(relPath: String): String? {
        if (relPath == "tasks.json") return "tasks/tasks.json"
        val m = GLOBAL_ROOT_TASKS_RE.matchEntire(relPath) ?: return null
        return "global/${m.groupValues[1]}/resource/tasks/tasks.json"
    }
}
