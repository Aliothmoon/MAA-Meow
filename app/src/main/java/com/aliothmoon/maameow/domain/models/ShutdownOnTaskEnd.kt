package com.aliothmoon.maameow.domain.models

/** 任务自动结束后关机；ONCE 只管当前或下一轮，这一轮结束即作废，手动停止也算 */
enum class ShutdownOnTaskEnd {
    OFF,
    ONCE,
    ALWAYS,
}
