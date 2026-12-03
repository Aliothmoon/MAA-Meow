package com.aliothmoon.maameow.remote

import android.os.ParcelFileDescriptor
import android.os.Parcelable
import kotlinx.parcelize.Parcelize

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
    }
}
