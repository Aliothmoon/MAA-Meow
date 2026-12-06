package com.aliothmoon.maameow.remote

import android.os.ParcelFileDescriptor
import android.os.Parcelable
import com.aliothmoon.maameow.domain.service.MaaVfsPaths
import com.aliothmoon.maameow.utils.log.LogCatalog
import kotlinx.parcelize.Parcelize
import java.io.File

/** 挂载表的一行，取值与 worker_proto.h 的 MountEntry 对齐 */
@Parcelize
data class CoreMount(
    val kind: Int,
    val vpath: String,
    val fd: ParcelFileDescriptor? = null,
    val role: Int = 0,
    val extraPath: String = "",
    val offset: Long = 0,
    val length: Long = 0,
) : Parcelable {
    companion object {
        const val KIND_PACK = 1
        const val KIND_FILE = 2
        const val KIND_FIXED = 3
        const val KIND_LOCAL = 4

        const val ROLE_ASST_SLOT0 = 1
        const val ROLE_ASST_SLOT1 = 2
        const val ROLE_ASST_CTL = 3
        const val ROLE_CRASH_LOG = 4
        const val ROLE_CORE_LOG_SLOT = 5

        /** worker 自身日志环：旧→新排好，最后一个续写；不能 O_TRUNC，重启 worker 不抹掉崩前日志 */
        fun coreLogSlots(dir: File): List<CoreMount> =
            LogCatalog.CORE.openAppend(dir).mapIndexed { order, fd ->
                CoreMount(
                    KIND_FIXED,
                    "${MaaVfsPaths.USER_DIR}/.core_log/$order",
                    fd = fd,
                    role = ROLE_CORE_LOG_SLOT,
                    offset = order.toLong(),
                    length = LogCatalog.CORE.segmentBytes,
                )
            }
    }
}
