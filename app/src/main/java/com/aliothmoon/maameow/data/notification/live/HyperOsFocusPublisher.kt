package com.aliothmoon.maameow.data.notification.live

import android.app.Notification
import android.content.Context
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Icon
import android.os.Bundle
import androidx.core.graphics.drawable.toBitmap
import com.aliothmoon.maameow.data.preferences.AppSettingsManager.LiveUpdateChipContent
import com.aliothmoon.maameow.domain.notification.LiveBackend
import com.aliothmoon.maameow.domain.notification.LiveCapability
import com.aliothmoon.maameow.domain.notification.LiveCategory
import com.aliothmoon.maameow.domain.notification.LiveNotifyIds
import com.aliothmoon.maameow.domain.notification.LiveSession
import com.aliothmoon.maameow.domain.notification.LiveUpdatePublisher
import com.xzakota.hyper.notification.focus.FocusNotification
import com.xzakota.hyper.notification.island.model.TextInfo
import timber.log.Timber
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class HyperOsFocusPublisher(
    context: Context,
    private val factory: LiveNotificationFactory,
    private val sequenceStore: FocusSequenceStore,
    private val xmsfGate: XmsfNetworkGate,
    promotedDetector: AospPromotedDetector,
    private val style: LiveUpdateStyle,
    private val trackerIcons: TrackerIconStore,
) : LiveUpdatePublisher {

    private val appContext = context.applicationContext
    private val plain = PlainNotificationPublisher(appContext, factory, promotedDetector)

    // 分队列：结果首浮的 xmsf 往返不拖住进度排空
    private val progressExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hyper-focus-progress").apply { isDaemon = true }
    }
    private val resultExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "hyper-focus-result").apply { isDaemon = true }
    }
    private val inFlightProgress = AtomicInteger(0)
    private val holdLock = Any()

    @Volatile
    private var progressGeneration = 0L
    private var progressHeld = false
    private var holdInFlight = false
    private var gateHeld = false

    // 缓存复用：进度 1Hz 刷新扛不住每次重新解码位图
    private val appIcon: Icon by lazy { loadAppIcon() }

    override val capability: LiveCapability
        get() = plain.capability.copy(
            backend = LiveBackend.HYPER_OS_FOCUS,
            focusLikely = true,
            focusGranted = true,
        )

    override fun build(session: LiveSession): Notification = assemble(session)

    /** 通知发出瞬间就会触发云端鉴权，闸门必须先拿到手；调用方保证非主线程 */
    override fun prepareProgress() {
        holdProgress(expectedGeneration = null)
    }

    override fun publish(session: LiveSession) {
        if (session.sessionId == LiveNotifyIds.PROGRESS_SESSION) {
            val generation = progressGeneration
            submitProgressTask { publishProgressSync(session, generation) }
        } else {
            resultExecutor.execute { publishResultSync(session) }
        }
    }

    // FGS 首发保持同步：startForeground 需复用同一实例
    override fun publishForeground(session: LiveSession): Notification {
        val generation = if (session.sessionId == LiveNotifyIds.PROGRESS_SESSION) {
            synchronized(holdLock) { ++progressGeneration }
        } else {
            progressGeneration
        }
        val notification = assemble(session)
        plain.notifyOrSkip(session.sessionId, notification)
        // 正常路径 prepareProgress 已持有；这里只兜底，且不在主线程上做 shell 往返
        if (needsHold(session)) {
            submitProgressTask { holdProgress(expectedGeneration = generation) }
        }
        return notification
    }

    override fun cancel(sessionId: String) {
        // 在途进度可能晚于同步 cancel 落地，队尾再补一次
        if (sessionId == LiveNotifyIds.PROGRESS_SESSION) {
            val generation = invalidateAndReleaseProgress()
            plain.cancel(sessionId)
            if (inFlightProgress.get() > 0) {
                submitProgressTask {
                    if (generation == progressGeneration) {
                        plain.cancel(sessionId)
                    }
                }
            }
            return
        }
        plain.cancel(sessionId)
    }

    override fun flushProgress(onFlushed: () -> Unit) {
        if (inFlightProgress.get() == 0) {
            onFlushed()
            return
        }
        progressExecutor.execute { onFlushed() }
    }

    private fun submitProgressTask(task: () -> Unit) {
        inFlightProgress.incrementAndGet()
        try {
            progressExecutor.execute {
                try {
                    task()
                } finally {
                    inFlightProgress.decrementAndGet()
                }
            }
        } catch (t: Throwable) {
            inFlightProgress.decrementAndGet()
            throw t
        }
    }

    private fun publishProgressSync(session: LiveSession, generation: Long) {
        if (generation != progressGeneration) return
        if (needsHold(session) && !holdProgress(expectedGeneration = generation)) return
        val notification = assemble(session)
        if (generation != progressGeneration) return
        plain.notifyOrSkip(session.sessionId, notification)
    }

    private fun publishResultSync(session: LiveSession) {
        val notification = assemble(session)
        val firstResultFloat = session.category == LiveCategory.RESULT &&
                session.firstFloat &&
                !isHeld()
        if (firstResultFloat) {
            xmsfGate.pulse { plain.notifyOrSkip(session.sessionId, notification) }
        } else {
            plain.notifyOrSkip(session.sessionId, notification)
        }
    }

    private fun needsHold(session: LiveSession): Boolean =
        session.category == LiveCategory.PROGRESS && session.ongoing

    private fun isHeld(): Boolean = synchronized(holdLock) { progressHeld }

    // acquire 期间被撤销则补 release，保证严格配对
    private fun holdProgress(expectedGeneration: Long?): Boolean {
        synchronized(holdLock) {
            if (expectedGeneration != null && expectedGeneration != progressGeneration) {
                return false
            }
            if (progressHeld) return true
            progressHeld = true
            if (gateHeld || holdInFlight) return true
            holdInFlight = true
        }

        var acquired = false
        try {
            xmsfGate.acquire()
            acquired = true
        } finally {
            var needRelease = false
            synchronized(holdLock) {
                holdInFlight = false
                if (!acquired) {
                    progressHeld = false
                } else if (progressHeld) {
                    gateHeld = true
                } else {
                    gateHeld = false
                    needRelease = true
                }
            }
            if (needRelease) xmsfGate.release()
        }
        return expectedGeneration == null || expectedGeneration == progressGeneration
    }

    override fun onDeactivated() {
        invalidateAndReleaseProgress()
    }

    private fun invalidateAndReleaseProgress(): Long {
        var shouldRelease = false
        val generation = synchronized(holdLock) {
            progressGeneration++
            progressHeld = false
            if (gateHeld) {
                gateHeld = false
                shouldRelease = true
            }
            progressGeneration
        }
        if (shouldRelease) xmsfGate.release()
        return generation
    }

    private fun assemble(session: LiveSession): Notification {
        val extras = runCatching { buildFocusExtras(session) }
            .onFailure { Timber.e(it, "build HyperOS focus extras failed") }
            .getOrNull()
        return factory.build(
            session,
            requestPromoted = false,
            extras = extras,
            hyperIsland = true,
        )
    }

    private fun buildFocusExtras(session: LiveSession): Bundle {
        val notifyId = LiveNotifyIds.of(session.sessionId)
        val icon = appIcon
        val percent = session.progressPercent()
        val timeoutSec = session.timeoutSec
            ?: if (session.category == LiveCategory.PROGRESS) 86_400 else 120
        val appLabel = appContext.applicationInfo
            .loadLabel(appContext.packageManager)
            .toString()
            .ifBlank { session.capsuleText }
            .take(16)
        val headline = session.title.take(40)
        val body = session.text.take(80)
        val island = islandTexts(session, percent)
        val aod = if (session.category == LiveCategory.RESULT) {
            session.capsuleText.take(8)
        } else {
            island.aod
        }
        return FocusNotification.buildV3 {
            val progressColor = style.progressColorHexOrNull(session.isError) ?: PROGRESS_COLOR
            val appPic = createPicture(PIC_PROGRESS_APP, icon)
            val capsulePic = createPicture(PIC_PROGRESS_CAPSULE, trackerIcon() ?: icon)
            business = if (session.category == LiveCategory.PROGRESS) {
                BUSINESS_PROGRESS
            } else {
                BUSINESS_RESULT
            }
            this.notifyId = notifyId.toString()
            updatable = true
            isShowNotification = true
            reopen = "reopen"
            timeout = (timeoutSec / 60).coerceAtLeast(5)
            sequence = sequenceStore.next(notifyId)
            aodTitle = aod
            ticker = "$headline $aod".trim().take(40)
            tickerPic = capsulePic
            filterWhenNoPermission = false
            showSmallIcon = false
            enableFloat = false
            islandFirstFloat = session.firstFloat
            hideDeco = false
            if (session.firstFloat) {
                outEffectSrc = "glow"
            }

            chatInfo {
                // 不设 picProfile：MIUI 会给它叠一个发送方应用角标，而头像本就是本应用图标
                title = headline
                content = body
            }
            if (percent != null) {
                multiProgressInfo {
                    progress = percent
                    color = progressColor
                }
            }

            island {
                islandProperty = 1
                islandTimeout = timeoutSec
                dismissIsland = false
                islandOrder = false
                bigIslandArea {
                    val isProgress = session.category == LiveCategory.PROGRESS
                    imageTextInfoLeft {
                        type = 1
                        picInfo {
                            type = 1
                            pic = appPic
                        }
                        textInfo {
                            // 左栏=场景与进度
                            this.title = (if (isProgress) island.leftTitle else appLabel).take(16)
                            content = (if (isProgress) island.leftContent else session.progressLabel)
                                .orEmpty()
                                .take(8)
                            showHighlightColor = true
                        }
                    }
                    textInfo = TextInfo().apply {
                        title =
                            (if (isProgress) session.statusLine() else headline).take(18)
                        content = body.take(32)
                        showHighlightColor = true
                        narrowFont = true
                    }
                }
                smallIslandArea {
                    if (percent == null) {
                        picInfo {
                            type = 1
                            pic = capsulePic
                        }
                    } else {
                        combinePicInfo {
                            picInfo {
                                type = 1
                                pic = capsulePic
                            }
                            progressInfo {
                                progress = percent
                                colorReach = progressColor
                                colorUnReach = PROGRESS_UNREACH
                                isCCW = true
                            }
                        }
                    }
                }
            }
        }
    }

    private fun loadAppIcon(): Icon {
        val drawable = appContext.applicationInfo.loadIcon(appContext.packageManager)
        val bitmap = if (drawable is BitmapDrawable) drawable.bitmap else drawable.toBitmap()
        return Icon.createWithBitmap(bitmap)
    }

    private data class IslandTexts(
        val leftTitle: String,
        val leftContent: String,
        val aod: String,
    )

    // 岛左栏两行 + AOD，与原生单行胶囊结构不同，按显示内容各自组合
    private fun islandTexts(session: LiveSession, percent: Int?): IslandTexts {
        val taskName = session.title.take(16)
        val progressText = session.progressLabel.orEmpty().take(8)
        val percentText = percent?.let { "$it%" } ?: "…"
        val logText = session.statusLine().take(8)
        return when (style.chipContent) {
            LiveUpdateChipContent.BOTH -> IslandTexts(taskName, progressText, percentText)
            LiveUpdateChipContent.PROGRESS -> IslandTexts(progressText, "", percentText)
            LiveUpdateChipContent.TASK -> IslandTexts(taskName, "", taskName)
            LiveUpdateChipContent.LOG -> IslandTexts(taskName, logText, logText)
            LiveUpdateChipContent.NONE -> IslandTexts("", "", "")
        }
    }

    // DEFAULT 返回 null，岛沿用应用图标
    private fun trackerIcon(): Icon? =
        trackerIcons.bitmapOrNull()?.let { Icon.createWithBitmap(it) }

    private companion object {
        const val PIC_PROGRESS_APP = "miui.focus.pic_progress_app"
        const val PIC_PROGRESS_CAPSULE = "miui.focus.pic_progress_capsule"
        const val BUSINESS_PROGRESS = "download_progress"
        const val BUSINESS_RESULT = "maa_task"
        const val PROGRESS_COLOR = "#3482FF"
        const val PROGRESS_UNREACH = "#33FFFFFF"
    }
}
