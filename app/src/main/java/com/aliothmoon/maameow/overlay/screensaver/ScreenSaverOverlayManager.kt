package com.aliothmoon.maameow.overlay.screensaver

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.domain.service.MaaSessionLogger
import com.aliothmoon.maameow.domain.service.ScreenSaverController
import com.aliothmoon.maameow.theme.MaaMeowTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

class ScreenSaverOverlayManager(
    private val context: Context,
    private val sessionLogger: MaaSessionLogger
) : LifecycleOwner, SavedStateRegistryOwner, ScreenSaverController {

    private val windowManager by lazy {
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }

    // 同步 Handler，确保 post 排在 ViewRootImpl 的 MSG_DIE 之后
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    private val savedStateRegistryController = SavedStateRegistryController.create(this)
    private var lifecycleReady = false

    private val coordinator = ScreenSaverOverlayCoordinator(AndroidWindowHost())

    val showing: StateFlow<Boolean> get() = coordinator.showing

    /** Lifecycle 须主线程；Koin 可能在 IO 构造，推迟到 show */
    private fun ensureLifecycleReady() {
        if (lifecycleReady) return
        savedStateRegistryController.performRestore(null)
        lifecycle.currentState = Lifecycle.State.CREATED
        lifecycleReady = true
    }

    override val lifecycle: Lifecycle
        field = LifecycleRegistry(this)
    override val savedStateRegistry: SavedStateRegistry get() = savedStateRegistryController.savedStateRegistry

    override fun isShowing(): Boolean = coordinator.isShowing()

    override suspend fun show(): Boolean = coordinator.show()

    override suspend fun hide() = coordinator.hide()

    private inner class AndroidWindowHost : ScreenSaverWindowHost<ComposeView> {

        override fun createView(
            onUnlock: () -> Unit,
            onBrightnessChange: (Float) -> Unit,
        ): ComposeView {
            ensureLifecycleReady()
            return ComposeView(context).apply {
                setViewTreeLifecycleOwner(this@ScreenSaverOverlayManager)
                setViewTreeSavedStateRegistryOwner(this@ScreenSaverOverlayManager)

                setContent {
                    MaaMeowTheme(themeMode = AppSettingsManager.ThemeMode.DARK) {
                        val baseDensity = LocalDensity.current
                        CompositionLocalProvider(
                            LocalDensity provides Density(
                                density = baseDensity.density,
                                fontScale = baseDensity.fontScale.coerceIn(0.85f, 1.3f)
                            )
                        ) {
                            ScreenSaverView(
                                sessionLogger = sessionLogger,
                                onUnlock = onUnlock,
                                onBrightnessChange = onBrightnessChange,
                            )
                        }
                    }
                }
            }
        }

        override fun addView(view: ComposeView) {
            windowManager.addView(view, createLayoutParams())
            // 排除底部手势区域，防止系统后退手势拦截横向滑动
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                view.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                    val barHeightPx = (v.resources.displayMetrics.density * 120).toInt()
                    v.systemGestureExclusionRects =
                        listOf(Rect(0, v.height - barHeightPx, v.width, v.height))
                }
            }
        }

        override fun setBrightness(view: ComposeView, value: Float) {
            val params = view.layoutParams as? WindowManager.LayoutParams ?: return
            if (params.screenBrightness == value) return
            params.screenBrightness = value
            windowManager.updateViewLayout(view, params)
        }

        override fun resetWindowParams(view: ComposeView) {
            val params = view.layoutParams as? WindowManager.LayoutParams ?: return
            resetScreenSaverWindowParams(params)
            windowManager.updateViewLayout(view, params)
        }

        override fun removeView(view: ComposeView) {
            windowManager.removeView(view)
        }

        override fun isAttachedToWindow(view: ComposeView): Boolean = view.isAttachedToWindow

        override fun doOnWindowDetached(view: ComposeView, action: () -> Unit): () -> Unit {
            val listener = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) = Unit
                override fun onViewDetachedFromWindow(v: View) {
                    v.removeOnAttachStateChangeListener(this)
                    action()
                }
            }
            view.addOnAttachStateChangeListener(listener)
            return { view.removeOnAttachStateChangeListener(listener) }
        }

        override fun postOnMainQueue(action: () -> Unit): Boolean = mainHandler.post(action)

        override fun onShown() {
            lifecycle.currentState = Lifecycle.State.STARTED
            lifecycle.currentState = Lifecycle.State.RESUMED
        }

        override fun onHidden() {
            if (lifecycleReady && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                lifecycle.currentState = Lifecycle.State.STARTED
                lifecycle.currentState = Lifecycle.State.CREATED
            }
        }

        override fun elapsedRealtime(): Long = SystemClock.elapsedRealtime()
    }

    private fun createLayoutParams(): WindowManager.LayoutParams {
        val type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY

        @Suppress("DEPRECATION")
        val flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED

        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            flags,
            // 整屏纯黑，不透明省掉与下层的混合
            PixelFormat.OPAQUE
        ).apply {
            gravity = Gravity.CENTER
            screenBrightness = DIM_BRIGHTNESS // 设置屏幕亮度极暗以省电和防烧屏
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }
}

internal fun resetScreenSaverWindowParams(params: WindowManager.LayoutParams) {
    params.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
    params.flags = params.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON.inv()
}

internal interface ScreenSaverWindowHost<V : Any> {
    fun createView(onUnlock: () -> Unit, onBrightnessChange: (Float) -> Unit): V
    fun addView(view: V)
    fun setBrightness(view: V, value: Float)
    fun resetWindowParams(view: V)
    fun removeView(view: V)
    fun isAttachedToWindow(view: V): Boolean
    fun doOnWindowDetached(view: V, action: () -> Unit): () -> Unit
    fun postOnMainQueue(action: () -> Unit): Boolean
    fun onShown()
    fun onHidden()
    fun elapsedRealtime(): Long
}

internal class ScreenSaverOverlayCoordinator<V : Any>(
    private val host: ScreenSaverWindowHost<V>,
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val detachTimeoutMs: Long = DETACH_TIMEOUT_MS,
) {
    private var activeView: V? = null
    private var pendingDetach: CompletableDeferred<Unit>? = null

    private val _showing = MutableStateFlow(false)
    val showing: StateFlow<Boolean> = _showing.asStateFlow()

    fun isShowing(): Boolean = _showing.value

    suspend fun show(): Boolean = withContext(mainDispatcher) { showInternal() }

    suspend fun hide() {
        val detach = withContext(mainDispatcher) {
            hideInternal() ?: pendingDetach
        } ?: return

        val completed = withTimeoutOrNull(detachTimeoutMs) {
            detach.await()
            true
        } ?: false
        if (!completed) {
            Timber.w("ScreenSaver: timed out waiting for window detach after %dms", detachTimeoutMs)
            withContext(mainDispatcher) {
                if (pendingDetach === detach) pendingDetach = null
            }
        }
    }

    internal fun showInternal(): Boolean {
        if (_showing.value) return true

        var view: V? = null
        var added = false
        try {
            val created = host.createView(
                onUnlock = { hideInternal() },
                onBrightnessChange = ::setBrightness,
            )
            view = created
            host.addView(created)
            added = true
            activeView = created
            host.onShown()
            _showing.value = true
            Timber.i("ScreenSaver: shown")
        } catch (e: Exception) {
            Timber.e(e, "Failed to show screen saver overlay")
            if (added) {
                activeView = view
                hideInternal()
            } else {
                activeView = null
                _showing.value = false
            }
        }
        return _showing.value
    }

    internal fun setBrightness(value: Float) {
        val view = activeView ?: return
        runCatching { host.setBrightness(view, value) }
            .onFailure { Timber.w(it, "ScreenSaver: update brightness failed") }
    }

    internal fun hideInternal(): CompletableDeferred<Unit>? {
        val view = activeView ?: return null
        activeView = null

        val startedAt = host.elapsedRealtime()
        val attached = host.isAttachedToWindow(view)
        Timber.i("ScreenSaver: hide requested (attached=%s)", attached)

        val detach = CompletableDeferred<Unit>()
        pendingDetach = detach

        fun completeDetach(reason: String) {
            if (detach.complete(Unit)) {
                if (pendingDetach === detach) pendingDetach = null
                val elapsed = (host.elapsedRealtime() - startedAt).coerceAtLeast(0L)
                Timber.i("ScreenSaver: detached (%s, %dms)", reason, elapsed)
            }
        }

        var unregisterDetach: (() -> Unit)? = null
        if (attached) {
            unregisterDetach = host.doOnWindowDetached(view) {
                // 早于 mWindowSession.remove()，再 post 一次等 remove RPC 返回
                if (!host.postOnMainQueue { completeDetach("window_detached") }) {
                    completeDetach("window_detached_no_post")
                }
            }
        }

        try {
            runCatching { host.onHidden() }
                .onFailure { Timber.w(it, "ScreenSaver: lifecycle teardown failed") }
            runCatching { host.resetWindowParams(view) }
                .onFailure { Timber.w(it, "ScreenSaver: reset layout params before remove failed") }
            host.removeView(view)
            if (!attached) {
                // 首帧前未 attach 不会触发 detach 回调，同步 post 排在 MSG_DIE 后
                if (!host.postOnMainQueue { completeDetach("not_attached_post") }) {
                    completeDetach("not_attached_immediate")
                }
            }
        } catch (e: Exception) {
            unregisterDetach?.invoke()
            Timber.e(e, "Failed to hide screen saver overlay")
            completeDetach("remove_failed")
        } finally {
            _showing.value = false
        }

        return detach
    }

    companion object {
        internal const val DETACH_TIMEOUT_MS = 500L
    }
}
