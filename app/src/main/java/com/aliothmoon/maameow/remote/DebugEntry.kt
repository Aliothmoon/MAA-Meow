package com.aliothmoon.maameow.remote

import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/** worker 本地 debug 目录下的一个文件，path 相对 debug 根 */
@Parcelize
data class DebugEntry(
    val path: String,
    val size: Long,
    val mtime: Long,
) : Parcelable
