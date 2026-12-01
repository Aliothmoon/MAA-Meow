package com.aliothmoon.maameow.remote

import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.view.Surface
import androidx.core.graphics.scale
import com.aliothmoon.maameow.BuildConfig
import com.aliothmoon.maameow.IBridgeShmCallback
import com.aliothmoon.maameow.ITouchEventCallback
import com.aliothmoon.maameow.RemoteService
import com.aliothmoon.maameow.bridge.NativeBridgeLib
import com.aliothmoon.maameow.constant.DefaultDisplayConfig
import com.aliothmoon.maameow.constant.DisplayMode
import com.aliothmoon.maameow.constant.TextInjectResult
import android.view.KeyEvent
import android.view.MotionEvent
import java.io.RandomAccessFile
import com.aliothmoon.maameow.constant.VirtualDisplayBackendMode
import com.aliothmoon.maameow.maa.InputControlUtils
import com.aliothmoon.maameow.remote.internal.ActivityUtils
import com.aliothmoon.maameow.remote.internal.BackgroundDisplay
import com.aliothmoon.maameow.remote.internal.GameAudioMuteController
import com.aliothmoon.maameow.remote.internal.GameFpsMonitor
import com.aliothmoon.maameow.remote.internal.GestureRecorder
import com.aliothmoon.maameow.remote.internal.LegacyElevatedFiles
import com.aliothmoon.maameow.remote.internal.PermissionGrantHelper
import com.aliothmoon.maameow.remote.internal.PowerController
import com.aliothmoon.maameow.remote.internal.PrimaryDisplayManager
import com.aliothmoon.maameow.remote.internal.ProcessExitQuery
import com.aliothmoon.maameow.remote.internal.ProcessLiveness
import com.aliothmoon.maameow.remote.internal.RemoteUtils
import com.aliothmoon.maameow.remote.internal.ScreenManager
import com.aliothmoon.maameow.remote.internal.StaleFrameGuard
import com.aliothmoon.maameow.remote.internal.SystemLogDump
import com.aliothmoon.maameow.remote.internal.ThreadDump
import java.util.concurrent.atomic.AtomicBoolean
import com.aliothmoon.maameow.remote.internal.WakeUnlockController
import com.aliothmoon.maameow.remote.internal.XmsfFirewall
import com.aliothmoon.maameow.remote.recovery.RecoveryCoordinator
import com.aliothmoon.maameow.root.ProcessExit
import com.aliothmoon.maameow.root.RootUserService
import com.aliothmoon.maameow.third.Command
import com.aliothmoon.maameow.third.FakeContext
import com.aliothmoon.maameow.third.Ln
import com.aliothmoon.maameow.utils.log.NativeLogLib
import com.aliothmoon.maameow.third.Workarounds
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

class RemoteServiceImpl : RemoteService.Stub() {

    companion object {
        private const val TAG = "RemoteService"
        private const val JPEG_MAX_EDGE = 1280
        private const val PREVIEW_SHUTDOWN_TIMEOUT_MS = 1_000L
        private const val FIRST_FRAME_TIMEOUT_MS = 5_000L
        private const val FIRST_FRAME_POLL_MS = 50L

        /**
         * 逐项兜错，一项失败不连累后面的；退出期限可能截断，用户看得见又不会自愈的排前面
         * xmsf 下次 setup 会兜底，MaaCore 最可能卡住且随进程释放，垫底
         */
        @JvmStatic
        fun performEmergencyCleanup() {
            Ln.i("$TAG: performEmergencyCleanup triggered")
            RecoveryCoordinator.runEmergencyCleanupUnderLease {
                cleanupStep("display size") { ScreenManager.destroy() }
                cleanupStep("display power") { PowerController.destroy() }
                cleanupStep("game audio") { GameAudioMuteController.restoreAll() }
                cleanupStep("xmsf firewall") { XmsfFirewall.restoreIfNeeded() }
            }
        }

        private inline fun cleanupStep(name: String, block: () -> Unit) {
            runCatching(block).onFailure { Ln.e("$TAG: cleanup $name failed: ${it.message}") }
        }
    }

    init {
        RemoteBootTrace.mark("CTOR_START")
        // 正常退出走 ProcessExit 的 halt 不经这里，只兜直接 System.exit 的路径
        Runtime.getRuntime().addShutdownHook(Thread {
            runCatching { performEmergencyCleanup() }
        }.apply { name = "remote-shutdown-hook" })
    }

    private val virtualDisplayMode = AtomicInteger(DisplayMode.PRIMARY)
    /** 同一进程内 setup 幂等：成功后再调直接返回 OK，失败则下次重试 */
    @Volatile
    private var setup = false
    private val setupLock = Any()
    private val staleGuardActive = AtomicBoolean(false)

    // 当前附着的 :maacore 桥接会话（通道 1：只读 SHM 推送 + linkToDeath 清 pinned_slot）
    private val bridgeLock = Any()
    private var bridgeToken: IBinder? = null
    private var bridgeDeathRecipient: IBinder.DeathRecipient? = null
    private var bridgeShmCallback: IBridgeShmCallback? = null

    private val shmListener = object : NativeBridgeLib.ShmListener {
        override fun allocateShmPair(pixelsBytes: Long, ctrlBytes: Int): IntArray? {
            val cb = synchronized(bridgeLock) { bridgeShmCallback } ?: return null
            val pair = runCatching { cb.allocateShmPair(pixelsBytes, ctrlBytes) }
                .onFailure { Ln.w("$TAG: allocateShmPair via :maacore failed: ${it.message}") }
                .getOrNull() ?: return null
            if (pair.size != 2 || pair[0] == null || pair[1] == null) {
                pair.forEach { pfd -> runCatching { pfd?.close() } }
                return null
            }
            return intArrayOf(pair[0].detachFd(), pair[1].detachFd())
        }

        override fun onShmChanged(
            pixelsFd: ParcelFileDescriptor,
            ctrlFd: ParcelFileDescriptor,
        ) {
            val cb = synchronized(bridgeLock) { bridgeShmCallback } ?: return
            runCatching {
                cb.onShmAttached(pixelsFd, ctrlFd)
            }.onFailure { Ln.w("$TAG: push onShmAttached failed: ${it.message}") }
        }

        override fun onShmDetached(epoch: Int) {
            val cb = synchronized(bridgeLock) { bridgeShmCallback } ?: return
            runCatching { cb.onShmDetached(epoch) }
                .onFailure { Ln.w("$TAG: push onShmDetached failed: ${it.message}") }
        }
    }

    // 主屏真实触摸会占满全局 userActivity 节流，预览或任务期间单独给 VD 续命
    private val keepAliveLock = Any()
    private var taskKeepAlive = false
    private var previewKeepAlive = false

    init {
        // ctor 必须轻量：重活放 setup()，attach 前零阻塞
        if (NativeBridgeLib.LOADED) {
            NativeBridgeLib.setShmListener(shmListener)
        }
        Workarounds.apply()
        Ln.i("$TAG: RemoteServiceImpl created (lightweight ctor)")
        RemoteBootTrace.mark("CTOR_DONE")
    }

    override fun destroy() {
        ProcessExit.exit("destroy requested") {
            NativeBridgeLib.setShmListener(null)
            clearBridgeSession(null)
            InputControlUtils.setTouchCallback(null)
            GameFpsMonitor.stop()
            staleGuardActive.set(false)
            StaleFrameGuard.stop()
            shutdownPreview()
            performEmergencyCleanup()
        }
    }

    /**
     * 退出前断开预览 Surface：SurfaceView 的缓冲队列认不出 producer 进程死了，不断开的话
     * 这块 Surface 会一直算在本进程头上，下一个特权进程 `eglCreateWindowSurface` 报 already connected
     *
     * 排在 core 收尾之前：换资源档时新进程一秒多就会来接这块 Surface
     * 限时：渲染线程可能正卡在 swap 上，等不到就走，不能拖住进程退出
     */
    private fun shutdownPreview() {
        if (!NativeBridgeLib.LOADED) return
        val worker = Thread { NativeBridgeLib.shutdownPreview() }.apply {
            name = "preview-shutdown"
            isDaemon = true
            start()
        }
        runCatching { worker.join(PREVIEW_SHUTDOWN_TIMEOUT_MS) }
        if (worker.isAlive) Ln.w("$TAG: preview shutdown still running after ${PREVIEW_SHUTDOWN_TIMEOUT_MS}ms, leaving it")
    }

    override fun exit() = destroy()

    override fun version(): String {
        return """
            ==== Build Info ====
            BridgeInfo: ${NativeBridgeLib.ping()}
            =====================
        """.trimIndent()
    }

    override fun pid(): Int = Process.myPid()

    private fun ensureRecoveryReady(): Boolean =
        RecoveryCoordinator.ensureSessionReady(userId = RootUserService.callerUserId())

    override fun setup() {
        if (setup) return
        synchronized(setupLock) {
            if (setup) return
            RemoteBootTrace.mark("SETUP_BEGIN")
            ensureRecoveryReady()
            // 清上一实例可能残留的断网规则，同步执行先于业务 AIDL
            runCatching { XmsfFirewall.ensureRestored() }
                .onFailure { Ln.w("XmsFw boot restore failed: ${it.message}") }
            RemoteBootTrace.mark("SETUP_XMSF_RESTORED")
            Ln.i("NativeBridgeLib ping ${NativeBridgeLib.ping()}")
            // 不阻塞启动
            Thread({ PermissionGrantHelper.disablePhantomProcessKiller() }, "phantom-killer-setup").apply {
                isDaemon = true
                start()
            }
            setup = true
            RemoteBootTrace.mark("SETUP_DONE")
        }
    }

    override fun test(map: MutableMap<String, String>) {
    }

    // ---- :maacore 跨进程桥接（3 槽只读 SHM + linkToDeath + 统一控制分发）----

    override fun attachBridgeSession(clientToken: IBinder?, shmCallback: IBridgeShmCallback?) {
        if (clientToken == null || shmCallback == null) return
        val death = IBinder.DeathRecipient {
            Ln.w("$TAG: :maacore client died, clearing pinned SHM slot and stale guard")
            clearBridgeSession(clientToken)
        }
        val linked = synchronized(bridgeLock) {
            unlinkCurrentBridgeLocked()
            val ok = runCatching {
                clientToken.linkToDeath(death, 0)
                true
            }.onFailure {
                Ln.w("$TAG: bridge client linkToDeath failed: ${it.message}")
            }.getOrDefault(false)
            if (ok) {
                bridgeToken = clientToken
                bridgeDeathRecipient = death
                bridgeShmCallback = shmCallback
            }
            ok
        }
        if (!linked) {
            if (NativeBridgeLib.LOADED) {
                NativeBridgeLib.clearRemotePinnedSlot()
            }
            if (staleGuardActive.getAndSet(false)) {
                StaleFrameGuard.stop()
            }
            return
        }
        // 虚拟屏先于 :maacore 启动时，优先升级为客户端分配；已升级则经同一 onShmChanged 通道重推
        if (NativeBridgeLib.LOADED && !NativeBridgeLib.ensureClientAllocatedShm()) {
            NativeBridgeLib.pushCurrentShm()
        }
    }

    override fun detachBridgeSession(clientToken: IBinder?) {
        clearBridgeSession(clientToken)
    }

    private fun clearBridgeSession(expectedToken: IBinder?) {
        synchronized(bridgeLock) {
            if (expectedToken != null && bridgeToken !== expectedToken) return
            unlinkCurrentBridgeLocked()
        }
        if (NativeBridgeLib.LOADED) {
            NativeBridgeLib.clearRemotePinnedSlot()
        }
        if (staleGuardActive.getAndSet(false)) {
            StaleFrameGuard.stop()
        }
    }

    private fun unlinkCurrentBridgeLocked() {
        val tok = bridgeToken
        val dr = bridgeDeathRecipient
        if (tok != null && dr != null) {
            runCatching { tok.unlinkToDeath(dr, 0) }
        }
        bridgeToken = null
        bridgeDeathRecipient = null
        bridgeShmCallback = null
    }

    override fun dispatchTouch(action: Int, x: Int, y: Int, contact: Int, displayId: Int): Boolean =
        when (action) {
            MotionEvent.ACTION_DOWN -> InputControlUtils.down(x, y, contact, displayId)
            MotionEvent.ACTION_MOVE -> InputControlUtils.move(x, y, contact, displayId)
            MotionEvent.ACTION_UP -> InputControlUtils.up(x, y, contact, displayId)
            else -> false
        }

    override fun dispatchKey(action: Int, keyCode: Int, displayId: Int): Boolean =
        when (action) {
            KeyEvent.ACTION_DOWN -> InputControlUtils.keyDown(keyCode, displayId)
            KeyEvent.ACTION_UP -> InputControlUtils.keyUp(keyCode, displayId)
            else -> false
        }

    // MaaCore 拉起与 launchGame 共用：虚拟屏上校验没漂走、排除出最近任务，并等到首帧再返回
    override fun startGameOnDisplay(packageName: String?, displayId: Int, forceStop: Boolean): Boolean {
        if (packageName.isNullOrBlank()) return false
        if (displayId == PrimaryDisplayManager.DISPLAY_ID) {
            return ActivityUtils.startApp(packageName, displayId, forceStop)
        }
        val baseFrames = if (NativeBridgeLib.LOADED) NativeBridgeLib.getFrameCount() else 0L
        var ok = ActivityUtils.startApp(packageName, displayId, forceStop, true)
        if (ok) {
            ok = ActivityUtils.ensureAppOnDisplay(packageName, displayId)
            if (!ok) {
                Ln.e("$TAG: $packageName could not be pinned on display $displayId")
            }
        }
        if (ok) {
            ActivityUtils.excludeFromRecents(packageName, displayId)
            awaitFrameAfter(baseFrames)
            GameFpsMonitor.start(packageName)
        }
        return ok
    }

    private fun awaitFrameAfter(baseFrames: Long) {
        if (!NativeBridgeLib.LOADED) return
        var waited = 0L
        while (NativeBridgeLib.getFrameCount() <= baseFrames) {
            if (waited >= FIRST_FRAME_TIMEOUT_MS) {
                Ln.w("$TAG: no new frame within ${FIRST_FRAME_TIMEOUT_MS}ms after start")
                return
            }
            try {
                Thread.sleep(FIRST_FRAME_POLL_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
            waited += FIRST_FRAME_POLL_MS
        }
    }

    override fun setStaleFrameGuardActive(active: Boolean) {
        if (active) {
            staleGuardActive.set(true)
            StaleFrameGuard.blankIfVacant()
            StaleFrameGuard.start { staleGuardActive.get() }
        } else {
            staleGuardActive.set(false)
            StaleFrameGuard.stop()
        }
    }

    override fun purgeLegacyElevatedFiles(appRootDir: String?): Int {
        // 只认本包外置目录，防止误删别处的 shell 文件
        if (appRootDir.isNullOrBlank() || "/Android/data/${BuildConfig.APPLICATION_ID}/" !in appRootDir) return 0
        val deleted = runCatching { LegacyElevatedFiles.purge(File(appRootDir)) }
            .onFailure { Ln.w("$TAG: purge legacy elevated files failed: ${it.message}") }
            .getOrDefault(0)
        Ln.i("$TAG: purged $deleted legacy elevated-owned entries under $appRootDir")
        return deleted
    }

    override fun readRuntimeLogTail(fileName: String?, maxBytes: Int): String {
        if (fileName.isNullOrBlank() || '/' in fileName || ".." in fileName) return ""
        val file = File(RemoteRuntimePaths.RUNTIME_DIR, fileName)
        if (!file.isFile) return ""
        return runCatching {
            val cap = maxBytes.coerceIn(256, 65_536)
            RandomAccessFile(file, "r").use { raf ->
                val total = raf.length()
                if (total <= 0L) return@use ""
                val start = (total - cap).coerceAtLeast(0L)
                val toRead = (total - start).toInt()
                raf.seek(start)
                val buf = ByteArray(toRead)
                var filled = 0
                while (filled < toRead) {
                    val n = raf.read(buf, filled, toRead - filled)
                    if (n < 0) break
                    filled += n
                }
                var offset = 0
                if (start > 0L) {
                    // 跳过截断落在 UTF-8 多字节字符中间的前导续字节 (10xxxxxx)
                    while (offset < filled && (buf[offset].toInt() and 0xC0) == 0x80) {
                        offset++
                    }
                }
                if (offset >= filled) "" else String(buf, offset, filled - offset, Charsets.UTF_8)
            }
        }.getOrDefault("")
    }

    override fun screencap(width: Int, height: Int) {
    }

    /** 取当前帧交给 [block]，用完即回收；无帧或出错返回 null */
    private inline fun <T> withFrameBitmap(tag: String, block: (Bitmap) -> T?): T? {
        val bitmap = NativeBridgeLib.getFrameBufferBitmap() ?: run {
            Ln.w("$TAG: $tag - no frame available")
            return null
        }
        return try {
            block(bitmap)
        } catch (e: Exception) {
            Ln.e("$TAG: $tag error: ${e.message}")
            null
        } finally {
            bitmap.recycle()
        }
    }

    override fun captureFrameJpeg(quality: Int): ByteArray? = withFrameBitmap("captureFrameJpeg") { frame ->
        // 前台模式是原生分辨率，缩到长边 1280 免得撑爆 binder 缓冲
        val scale = JPEG_MAX_EDGE.toFloat() / maxOf(frame.width, frame.height)
        val bitmap = if (scale < 1f) {
            frame.scale((frame.width * scale).toInt(), (frame.height * scale).toInt())
        } else {
            frame
        }
        try {
            ByteArrayOutputStream().use { out ->
                if (bitmap.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(1, 100), out)) {
                    out.toByteArray()
                } else {
                    Ln.e("$TAG: captureFrameJpeg - JPEG compress failed")
                    null
                }
            }
        } finally {
            if (bitmap !== frame) bitmap.recycle()
        }
    }

    override fun captureFramePngToFd(outFd: ParcelFileDescriptor?): Boolean {
        if (outFd == null) {
            Ln.w("$TAG: captureFramePngToFd - null fd")
            return false
        }
        return ParcelFileDescriptor.AutoCloseOutputStream(outFd).use { out ->
            withFrameBitmap("captureFramePngToFd") { bitmap ->
                val ok = bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                if (!ok) Ln.e("$TAG: captureFramePngToFd - PNG compress failed")
                ok
            } ?: false
        }
    }

    override fun setForcedDisplaySize(width: Int, height: Int): Boolean {
        if (!ensureRecoveryReady()) return false
        return ScreenManager.setForcedDisplaySize(width, height)
    }

    override fun clearForcedDisplaySize(): Boolean {
        ensureRecoveryReady()
        return ScreenManager.clearForcedDisplaySize()
    }

    override fun grantPermissions(request: PermissionGrantRequest): PermissionStateInfo {
        val packageName = request.packageName
        val uid = if (request.uid > 0) request.uid
        else RemoteUtils.getAppUid(packageName).takeIf { it > 0 } ?: request.uid
        val p = request.permissions

        with(PermissionGrantHelper) {
            if (p and PermissionGrantRequest.PERM_FGS_SPECIAL_USE != 0) {
                grantForegroundServiceSpecialUse(packageName, uid)
            }
            if (p and PermissionGrantRequest.PERM_SCHEDULE != 0) {
                grantScheduleOps(packageName, uid)
            }
            return PermissionStateInfo(
                accessibilityPermission = p and PermissionGrantRequest.PERM_ACCESSIBILITY != 0 && grantAccessibilityService(
                    request.accessibilityServiceId
                ),
                floatingWindowPermission = p and PermissionGrantRequest.PERM_FLOATING_WINDOW != 0 && grantFloatingWindowPermission(
                    packageName,
                    uid
                ),
                notificationPermission = p and PermissionGrantRequest.PERM_NOTIFICATION != 0 && grantNotificationPermission(
                    packageName,
                    uid
                ),
                batteryOptimizationExempt = p and PermissionGrantRequest.PERM_BATTERY != 0 && grantBatteryOptimizationExemption(
                    packageName
                ),
                storagePermission = p and PermissionGrantRequest.PERM_STORAGE != 0 && grantStoragePermission(
                    packageName,
                    uid
                ),
                backgroundUnrestricted = p and PermissionGrantRequest.PERM_BACKGROUND != 0 && grantBackgroundUnrestricted(
                    packageName,
                    uid
                ),
            )
        }
    }

    override fun setMonitorSurface(surface: Surface?) {
        Ln.i("$TAG: setMonitorSurface(${surface != null})")
        try {
            NativeBridgeLib.setPreviewSurface(surface)
        } finally {
            // Binder 反序列化会新建 Surface 代理，native 已由 ANativeWindow_fromSurface 增持引用
            surface?.release()
        }
        synchronized(keepAliveLock) {
            previewKeepAlive = surface != null
            if (previewKeepAlive) backgroundDisplayId()?.let { PowerController.ensureDisplayAwake(it) }
            syncUserActivityKeepAlive()
        }
    }

    override fun setPreviewMinIntervalMs(intervalMs: Int) {
        if (NativeBridgeLib.LOADED) NativeBridgeLib.setPreviewMinIntervalMs(intervalMs)
    }

    override fun ensureLatestFrame(): Boolean =
        NativeBridgeLib.LOADED && NativeBridgeLib.ensureLatestFrame()

    override fun setTouchCallback(callback: ITouchEventCallback?) {
        Ln.i("$TAG: setTouchCallback(${callback != null})")
        InputControlUtils.setTouchCallback(callback)
    }

    override fun touchDown(x: Int, y: Int, contact: Int) {
        if (virtualDisplayMode.get() == DisplayMode.PRIMARY) return
        val displayId = BackgroundDisplay.displayId()
        if (displayId != DefaultDisplayConfig.DISPLAY_NONE) {
            InputControlUtils.down(x, y, contact, displayId)
        }
    }

    override fun touchMove(x: Int, y: Int, contact: Int) {
        if (virtualDisplayMode.get() == DisplayMode.PRIMARY) return
        val displayId = BackgroundDisplay.displayId()
        if (displayId != DefaultDisplayConfig.DISPLAY_NONE) {
            InputControlUtils.move(x, y, contact, displayId)
        }
    }

    override fun touchUp(x: Int, y: Int, contact: Int) {
        if (virtualDisplayMode.get() == DisplayMode.PRIMARY) return
        val displayId = BackgroundDisplay.displayId()
        if (displayId != DefaultDisplayConfig.DISPLAY_NONE) {
            InputControlUtils.up(x, y, contact, displayId)
        }
    }

    override fun touchCancel() {
        if (virtualDisplayMode.get() == DisplayMode.PRIMARY) return
        val displayId = BackgroundDisplay.displayId()
        if (displayId != DefaultDisplayConfig.DISPLAY_NONE) {
            InputControlUtils.cancel(displayId)
        }
    }

    override fun injectText(text: String?): Int {
        if (text.isNullOrEmpty()) return TextInjectResult.UNMAPPABLE
        val displayId = ownFocusDisplayId() ?: return TextInjectResult.REJECTED
        val directResult = InputControlUtils.injectAsciiText(text, displayId)
        if (directResult != TextInjectResult.UNMAPPABLE) return directResult
        if (!BackgroundDisplay.sharesDefaultClipboard()) {
            Ln.w("$TAG: injectText non-ASCII unsupported: VDM clipboard is isolated")
            return TextInjectResult.PASTE_UNSUPPORTED
        }
        return TextInjectResult.UNMAPPABLE
    }

    override fun sendKey(keyCode: Int, metaState: Int): Boolean {
        val displayId = ownFocusDisplayId() ?: return false
        return InputControlUtils.sendKey(keyCode, metaState, displayId)
    }

    private fun ownFocusDisplayId(): Int? {
        if (virtualDisplayMode.get() != DisplayMode.BACKGROUND) return null
        val st = BackgroundDisplay.status()
        if (st.displayId == DefaultDisplayConfig.DISPLAY_NONE || !st.hasOwnFocus) return null
        return st.displayId
    }

    override fun setDisplayPower(on: Boolean): Boolean {
        val ready = ensureRecoveryReady()
        if (!on && !ready) return false
        return PowerController.setDisplayPower(on)
    }

    @Synchronized
    override fun startVirtualDisplay(): Int {
        Ln.i("$TAG: startVirtualDisplay() ${virtualDisplayMode.get()}")
        return when (virtualDisplayMode.get()) {
            DisplayMode.PRIMARY -> PrimaryDisplayManager.start()
            DisplayMode.BACKGROUND -> startBackgroundDisplay()
            else -> DefaultDisplayConfig.DISPLAY_NONE
        }
    }


    private fun startBackgroundDisplay(): Int {
        val reused = BackgroundDisplay.displayId()
        if (reused != DefaultDisplayConfig.DISPLAY_NONE && !PowerController.ensureDisplayAwake(reused)) {
            Ln.w("$TAG: display $reused asleep, recreating")
            stopBackgroundDisplay()
        }
        return BackgroundDisplay.start().also { syncUserActivityKeepAlive() }
    }

    private fun stopBackgroundDisplay() {
        GameFpsMonitor.stop()
        StaleFrameGuard.stop()
        BackgroundDisplay.stop()
        syncUserActivityKeepAlive()
    }

    private fun backgroundDisplayId(): Int? = BackgroundDisplay.displayId().takeIf {
        virtualDisplayMode.get() == DisplayMode.BACKGROUND && it != DefaultDisplayConfig.DISPLAY_NONE
    }

    override fun setUserActivityKeepAlive(enabled: Boolean) {
        synchronized(keepAliveLock) {
            taskKeepAlive = enabled
            syncUserActivityKeepAlive()
        }
    }

    private fun syncUserActivityKeepAlive() = synchronized(keepAliveLock) {
        val target = PowerController.targetKeepAliveDisplay(
            backgroundDisplayId(),
            taskKeepAlive,
            previewKeepAlive,
        )
        if (target != null) {
            PowerController.startUserActivityKeepAlive(target)
        } else {
            PowerController.stopUserActivityKeepAlive()
        }
    }

    @Synchronized
    override fun stopVirtualDisplay() {
        Ln.i("$TAG: stopVirtualDisplay() ${virtualDisplayMode.get()}")
        when (virtualDisplayMode.get()) {
            DisplayMode.PRIMARY -> PrimaryDisplayManager.stop()
            DisplayMode.BACKGROUND -> stopBackgroundDisplay()
        }
        GameAudioMuteController.restoreAll()
    }

    override fun forceStopGame(packageName: String) {
        if (packageName.isBlank()) return
        ActivityUtils.forceStop(packageName, gameDisplayId())
    }

    override fun launchGame(packageName: String): Boolean {
        val displayId = gameDisplayId()
        if (packageName.isBlank() || displayId == DefaultDisplayConfig.DISPLAY_NONE) return false
        return startGameOnDisplay(packageName, displayId, false)
    }

    private fun gameDisplayId(): Int =
        if (virtualDisplayMode.get() == DisplayMode.BACKGROUND) BackgroundDisplay.displayId()
        else PrimaryDisplayManager.DISPLAY_ID

    override fun getGameFps(): Float = GameFpsMonitor.currentFps()

    override fun getVirtualDisplayStatus(): VirtualDisplayStatus = BackgroundDisplay.status()

    override fun dumpThreads(): String = ThreadDump.capture()

    override fun setPlayAudioOpAllowed(packageName: String?, isAllowed: Boolean): Boolean {
        if (packageName.isNullOrBlank()) return false
        if (!ensureRecoveryReady()) return false
        val ok = GameAudioMuteController.setMuted(packageName, muted = !isAllowed)
        if (!ok) {
            Ln.w("$TAG: setPlayAudioOpAllowed($packageName, allowed=$isAllowed) failed")
        }
        return ok
    }

    // 只认游戏主进程：probe 会把常驻的 包名:pushcore 这类子进程算成活着，游戏崩了也判不出
    override fun isAppAlive(packageName: String): Int = when (ProcessLiveness.pidof(packageName)) {
        ProcessLiveness.ALIVE -> AppAliveStatus.ALIVE
        ProcessLiveness.DEAD -> AppAliveStatus.DEAD
        ProcessLiveness.UNKNOWN -> AppAliveStatus.UNKNOWN
    }

    override fun isAppOnVirtualDisplay(packageName: String): Boolean {
        val targetDisplayId = BackgroundDisplay.displayId()
        if (targetDisplayId == DefaultDisplayConfig.DISPLAY_NONE) return true
        val onDisplay = ActivityUtils.isAppOnDisplay(packageName, targetDisplayId)
        // 游戏不是 MaaMeow 拉起的（未启用自动启动）时，这里是首次得知它在虚拟屏上
        if (onDisplay) {
            GameFpsMonitor.ensureStarted(packageName)
            // 拉回 / 重启后换了新任务也靠巡检补上
            ActivityUtils.excludeFromRecents(packageName, targetDisplayId)
        }
        return onDisplay
    }

    override fun moveAppToVirtualDisplay(packageName: String): Boolean {
        val targetDisplayId = BackgroundDisplay.displayId()
        if (targetDisplayId == DefaultDisplayConfig.DISPLAY_NONE) {
            Ln.w("$TAG: moveAppToVirtualDisplay: no active virtual display")
            return false
        }
        Ln.i("$TAG: moveAppToVirtualDisplay($packageName) -> display $targetDisplayId")
        return ActivityUtils.repinAppToDisplay(packageName, targetDisplayId)
    }

    /** @return [com.aliothmoon.maameow.constant.WakeUnlockResult] */
    override fun lockAndSleep(): Int = WakeUnlockController.lockAndSleep()

    /** @return [com.aliothmoon.maameow.constant.WakeUnlockResult] */
    override fun testUnlock(type: String?, payload: String?): Int =
        WakeUnlockController.testUnlock(type.orEmpty(), payload.orEmpty())

    override fun wakeAndLaunch(type: String?, payload: String?, launchIntent: Intent?): WakeOutcome =
        WakeUnlockController.wakeAndLaunch(type, payload.orEmpty(), launchIntent)

    override fun getLastWakeTrace(sinceElapsedMs: Long): String =
        WakeUnlockController.lastTrace(sinceElapsedMs)

    override fun startGestureRecord(timeoutMs: Int) = GestureRecorder.start(timeoutMs)

    /** @return [com.aliothmoon.maameow.domain.models.GestureRecordResult] 的 JSON */
    override fun pollGestureRecord(): String = GestureRecorder.poll()

    override fun cancelGestureRecord() = GestureRecorder.cancel()

    override fun isPackageInstalled(packageName: String): Boolean {
        return try {
            FakeContext.get().packageManager.getPackageInfo(packageName, 0)
            true
        } catch (e: Exception) {
            Ln.w("$TAG: isPackageInstalled: $packageName not found", e)
            false
        }
    }

    override fun dumpSystemLog(sinceMs: Long, untilMs: Long, pid: Int, processPrefix: String?): String {
        // 空前缀行行命中，会把整份系统日志带出设备
        if (processPrefix.isNullOrEmpty()) return "# missing process prefix"
        return SystemLogDump.dump(sinceMs, untilMs, pid, processPrefix)
    }

    override fun setLogMinPriority(priority: Int) {
        NativeLogLib.setMinPriority(priority)
    }

    override fun setLogTzOffsetSeconds(offsetSec: Int) {
        NativeLogLib.setTzOffsetSeconds(offsetSec)
    }

    override fun dumpCrashLog(deadPid: Int, processName: String?, sinceMs: Long): String {
        return SystemLogDump.dumpCrashLog(deadPid, processName.orEmpty(), sinceMs)
    }

    override fun dumpAvcDenied(packageName: String?, pids: IntArray?): String {
        if (packageName.isNullOrBlank()) return ""
        return SystemLogDump.dumpAvcDenied(packageName, pids ?: IntArray(0))
    }

    override fun getProcessExitRecords(packageName: String?, sinceMs: Long, maxNum: Int): List<ProcessExitRecord> =
        ProcessExitQuery.query(packageName, sinceMs, maxNum)

    override fun isSmartResolutionEnabled(): Boolean {
        return try {
            Command.execReadLine("settings", "get", "global", "low_resolution_switch")?.trim() == "1"
        } catch (e: Exception) {
            Ln.w("$TAG: read low_resolution_switch failed", e)
            false
        }
    }

    override fun getVisiblePackages(displayId: Int): List<String>? = ActivityUtils.visiblePackages(displayId)

    override fun setForceFullscreenOnVirtualDisplay(enabled: Boolean) {
        Ln.i("$TAG: setForceFullscreenOnVirtualDisplay($enabled)")
        ActivityUtils.forceFullscreenOnVirtualDisplay = enabled
    }

    override fun setPackageNetworkingEnabled(packageName: String?, enabled: Boolean): Boolean {
        if (packageName.isNullOrBlank()) return false
        val ready = ensureRecoveryReady()
        if (!enabled && !ready) return false
        return XmsfFirewall.setNetworkingEnabled(
            packageName,
            enabled
        )
    }

    override fun setVirtualDisplayResolution(width: Int, height: Int, dpi: Int) {
        Ln.i("$TAG: setVirtualDisplayResolution(${width}x${height}, dpi=$dpi)")
        BackgroundDisplay.setResolution(width, height, dpi)
        syncUserActivityKeepAlive()
    }

    @Synchronized
    override fun setVirtualDisplayBackend(mode: Int): Boolean {
        val label = when (mode) {
            VirtualDisplayBackendMode.AUTO -> "AUTO"
            VirtualDisplayBackendMode.LEGACY -> "LEGACY"
            VirtualDisplayBackendMode.VDM -> "VDM"
            else -> return false
        }
        if (mode == VirtualDisplayBackendMode.VDM
            && Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        ) return false
        if (BackgroundDisplay.backendMode == mode) return true
        // 不在运行时换后端：上一轮的屏还在就拒绝，由 App 侧先关屏
        val activeId = BackgroundDisplay.displayId()
        if (activeId != DefaultDisplayConfig.DISPLAY_NONE) {
            Ln.w("$TAG: refuse backend switch while displayId=$activeId is active")
            return false
        }
        BackgroundDisplay.stop()
        BackgroundDisplay.backendMode = mode
        Ln.i("$TAG: virtual display backend=$label")
        return true
    }

    @Synchronized
    override fun setVirtualDisplayMode(mode: Int): Boolean {
        when (mode) {
            DisplayMode.PRIMARY -> {
                virtualDisplayMode.set(mode)
                stopBackgroundDisplay()
                return true
            }

            DisplayMode.BACKGROUND -> {
                PrimaryDisplayManager.stop()
                virtualDisplayMode.set(mode)
                return true
            }
        }
        return false
    }
}
