package com.aliothmoon.maameow.domain.models

/** 外推通知类型，邮件据此标状态 */
enum class NotificationKind {
    TASK_COMPLETE,
    TASK_COMPLETE_WITH_ERRORS,
    TASK_ERROR,
    HANDOVER_REQUIRED,
}
