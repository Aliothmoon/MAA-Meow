@file:JvmName("ProcessNames")

package com.aliothmoon.maameow.root

/** UserHandle.PER_USER_RANGE，隐藏常量 */
private const val PER_USER_RANGE = 100_000

fun userIdOf(uid: Int): Int = uid / PER_USER_RANGE

/** 多用户/应用分身共用同一个提权环境，非主用户进程名加 _u<userId> 区分，避免互相误杀 */
fun elevatedProcessName(packageName: String, suffix: String, userId: Int): String =
    if (userId == 0) "$packageName:$suffix" else "$packageName:${suffix}_u$userId"
