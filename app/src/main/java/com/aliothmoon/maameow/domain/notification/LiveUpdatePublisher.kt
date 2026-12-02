package com.aliothmoon.maameow.domain.notification

import android.app.Notification
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

interface LiveUpdatePublisher {
    val capability: LiveCapability

    /** 丢掉探测缓存后重新取；设置页刷新用 */
    fun refreshCapability(): LiveCapability = capability

    fun notifyId(sessionId: String): Int = LiveNotifyIds.of(sessionId)
    fun build(session: LiveSession): Notification
    fun buildPlain(session: LiveSession): Notification = build(session)
    fun publish(session: LiveSession)

    /** 不走超级岛 / 实时更新，只发普通通知 */
    fun publishPlain(session: LiveSession) = publish(session)

    /** 影响渲染结果的配置变化（样式、后端选择），不含会话内容 */
    val renderChanges: Flow<Unit>
        get() = emptyFlow()

    /** 进度会话即将开始，后端可在此做耗时准备（HyperOS 断网闸门）；调用方须保证不在主线程 */
    fun prepareProgress() = Unit

    /** 构建一次、先 notify、返回同一实例供 FGS startForeground 用 */
    fun publishForeground(session: LiveSession): Notification
    fun cancel(sessionId: String)

    /** 在途进度通知都发出后回调，可能在后台线程 */
    fun flushProgress(onFlushed: () -> Unit) = onFlushed()

    /** 被 Router 切走时释放本后端占用的资源 */
    fun onDeactivated() = Unit
}
