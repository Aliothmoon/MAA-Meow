package com.aliothmoon.maameow.domain.service

import com.alibaba.fastjson2.JSONObject
import com.aliothmoon.maameow.domain.models.VirtualDisplayBackend
import com.aliothmoon.maameow.domain.models.WorkerExit
import com.aliothmoon.maameow.domain.state.MaaExecutionState
import com.aliothmoon.maameow.maa.AsstMsg
import com.aliothmoon.maameow.maa.task.MaaTaskParams
import com.aliothmoon.maameow.remote.VirtualDisplayStatus
import com.aliothmoon.maameow.schedule.model.ExecutionResult

/** 除 [onAppExit] 外全部方法可在任意线程调用且不阻塞；开关关着或构建没带 DSN 时空转 */
interface RunTelemetry {

    /** 会话开启之后、追加任务之前调用；返回本轮的关联 ID，未启用时为 null */
    fun onRunStarted(
        kind: RunKind,
        tasks: List<MaaTaskParams>,
        launchSource: RunLaunchSource = RunLaunchSource.MANUAL,
        coldWake: Boolean? = null,
        trigger: RunTrigger? = null,
    ): String?

    fun onTaskRegistered(taskId: Int, params: String)

    fun onVirtualDisplayStarted(mode: VirtualDisplayBackend, status: VirtualDisplayStatus)

    fun onGameProcessGone(kind: GameExitCause.Kind?)

    /** 发起停止时调 */
    fun onStopRequested(origin: MaaCompositionService.StopOrigin)

    fun onCallback(message: AsstMsg, details: JSONObject?)

    /** [code] 是失败环节的状态码；哪些算故障由实现筛 */
    fun onStartFailed(code: String, cause: Throwable? = null)

    fun onPreloadFailed(code: String, cause: Throwable? = null)

    /** [state] 须是置 ERROR 之前的执行状态 */
    fun onServiceDied(state: MaaExecutionState, info: ServiceDeathInfo)

    /** 启动以外的提权侧调用卡死；启动时的走 [onStartFailed] */
    fun onRemoteCallStuck(call: String, threadDump: String?)

    /** 定时或外部触发的一次启动收尾，成功与否都调；哪些结果算故障由实现筛 */
    fun onLaunchFinished(outcome: LaunchOutcome)

    /** 发出 Shizuku 未运行提醒时调 */
    fun onShizukuDown(afterBoot: Boolean, enabledSchedules: Int)

    /** 进程马上要退出：挂起到在途上报发完，再关 SDK 把队列发出去 */
    suspend fun onAppExit()
}

data class LaunchOutcome(
    val result: ExecutionResult,
    /** 终局文案的英文模板，不随界面语言和参数变，用来归类；没有文案时为 null */
    val reason: String?,
    /** 按界面语言解析好的完整文案 */
    val message: String?,
    /** 实际触发比计划时间晚了多少；非定时触发没有计划时间 */
    val delayMs: Long?,
    val runMode: String,
    /** 触发日志相对 debug 目录的路径 */
    val logFile: String,
    /** 唤醒解锁没成时才有 */
    val unlock: UnlockAttempt? = null,
    val triggerSource: RunTriggerSource? = null,
)

/** 一次唤醒解锁；不带凭证本身 */
data class UnlockAttempt(
    /** 设置里选的解锁方式 */
    val type: String,
    /** 凭证是否配好：PIN 已填或手势已录 */
    val ready: Boolean,
    /** 提权侧结果，[WakeUnlockEngine.WakeResult] 的小写名 */
    val result: String,
    /** 唤醒前是否熄屏；优先取提权侧 wasOn，拿不到时退回主进程唤醒前采样 */
    val coldWake: Boolean? = null,
    /** 失败快照里的焦点窗口归类，不含窗口标题或第三方包名 */
    val focusKind: String? = null,
    /** 失败快照时的屏幕状态 */
    val postScreen: String? = null,
    /** dismissKeyguard 回调终局 */
    val dismissCb: String? = null,
    /** 首次注入前的屏幕状态 */
    val startScreen: String? = null,
    /** 注入刚结束时的屏幕状态 */
    val endScreen: String? = null,
    /** 唤醒时的面板过渡（off_to_on / doze_to_on / on_to_on / not_on） */
    val initDisplay: String? = null,
    /** 注入事件送达情况（all / partial / none） */
    val delivery: String? = null,
    /** 锁屏被闹钟、来电等界面盖住 */
    val occluded: Boolean? = null,
    /** 失败快照时锁屏密码界面是否弹出 */
    val bouncer: Boolean? = null,
    /** 注入后系统校验凭证的次数；读不到为 null */
    val verify: Int? = null,
    /** 是否录了指纹或人脸 */
    val biometrics: Boolean? = null,
    /** 解锁开始到首次注入凭证 */
    val injectAtMs: Long? = null,
    /** 注入结束到锁屏消失，只有成功才有 */
    val acceptMs: Long? = null,
)

enum class RunKind(val value: String) {
    CHAIN("chain"),

    /** 作业、工具箱、小游戏 */
    AUX("aux"),
}

enum class RunLaunchSource(val value: String) {
    MANUAL("manual"),
    SCHEDULE("schedule"),
    EXTERNAL("external"),
}

data class RunTrigger(
    val source: RunTriggerSource,
    val delayMs: Long,
    val unlock: UnlockAttempt? = null,
)

enum class RunTriggerSource(val value: String) {
    ALARM("alarm"),
    DAEMON("daemon"),
    DAEMON_ACTIVITY("daemon_activity");

    val byDaemon: Boolean get() = this != ALARM

    companion object {
        fun of(value: String?): RunTriggerSource = entries.firstOrNull { it.value == value } ?: ALARM
    }
}

data class ServiceDeathInfo(
    val cause: Cause,
    val pid: Int? = null,
    val diedAtMs: Long = System.currentTimeMillis(),
    /** worker 的退出方式，只在 [Cause.CORE_DIED] 时有 */
    val exit: WorkerExit? = null,
) {
    enum class Cause(val wireValue: String) {
        REMOTE_DIED("died"),
        REMOTE_ERROR("error"),
        REMOTE_REPLACED("replaced"),
        CORE_DIED("core_died"),
    }
}
