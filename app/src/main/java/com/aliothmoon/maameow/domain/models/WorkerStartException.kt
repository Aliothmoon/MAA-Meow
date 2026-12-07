package com.aliothmoon.maameow.domain.models

/** MaaCore worker 没能就绪；[exit] 为 null 表示没等到它退出 */
class WorkerStartException(val exit: WorkerExit?, detail: String) :
    IllegalStateException("start MaaCore worker failed: $detail") {

    /** hook 装不上（虚拟机、精简 ROM 等），换几次都一样 */
    val environmentUnsupported: Boolean
        get() = exit != null && !exit.signaled && exit.value == WorkerExit.EXIT_HOOK_UNSUPPORTED
}
