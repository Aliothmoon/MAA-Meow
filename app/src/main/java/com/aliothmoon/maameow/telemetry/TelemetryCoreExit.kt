package com.aliothmoon.maameow.telemetry

import com.aliothmoon.maameow.domain.models.WorkerExit
import io.sentry.SentryEvent

/** worker 意外退出的方式：信号或退出码，被看门狗杀掉的另分类 */
internal object TelemetryCoreExit {

    const val REASON_TAG = "core_exit.reason"
    const val STATUS_TAG = "core_exit.status"

    fun applyTo(event: SentryEvent, exit: WorkerExit) {
        event.setTag(REASON_TAG, exit.kind)
        event.setTag(STATUS_TAG, exit.status)
    }
}
