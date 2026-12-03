package com.aliothmoon.maameow.remote

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/** worker 事件；seq 由 RemoteService 编号，跨 worker 重启单调递增 */
@Parcelize
data class CoreEvent(
    val seq: Long,
    val msg: Int,
    val json: String,
) : Parcelable {
    companion object {
        /** worker 退出记录，json 为 {"pid","signaled","value","reason"} */
        const val WORKER_EXITED = -100
    }
}
