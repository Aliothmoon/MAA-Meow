package com.aliothmoon.maameow.telemetry

import com.aliothmoon.maameow.utils.log.LogCatalog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.nio.ByteBuffer
import com.aliothmoon.maameow.remote.RemoteRuntimePaths
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * 给事件配证据，沿用 MaaFwApp `TaskFailureReporter`
 *
 * 取证出任何岔子事件照发，只是不带证据；取证那一会儿进程被杀则事件丢失
 * 各方法由调用方串行调用
 */
internal class IncidentReporter(
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val store: () -> EvidenceStore,
    /** 当前保存着的密钥明文，日志离开设备前换成掩码 */
    private val secrets: suspend () -> Collection<String>,
    private val encodeImage: (ByteArray) -> ByteArray?,
    /** 前台模式下 Core 截的是主屏，可能拍到别的应用，不带 */
    private val imagesAllowed: () -> Boolean,
    private val attachmentSampleRate: Double,
    /** 发事件前在后台补刷状态（如未走开跑流程的运行环境 tag），超时或异常不挡事件 */
    private val beforeSend: suspend (Incident) -> Unit = {},
    /** worker 的日志先镜像到外置再取证 */
    private val flushLogs: suspend () -> Unit = {},
    private val pullDaemonLog: suspend () -> String? = { null },
    private val send: suspend (Incident, Evidence) -> Unit,
) {

    private var workers: Job = SupervisorJob()
    private var runStart: Deferred<EvidenceStart>? = null
    private var taskStart: Deferred<EvidenceStart>? = null

    /** 会话日志每轮一个新文件，开跑时认一次，这一轮的任务都用它 */
    @Volatile
    private var sessionLog: EvidenceFile? = null

    @Volatile
    private var processLogs: List<EvidenceFile>? = null

    /** 这一轮里已经配过截图的失败；同一个失败反复出现时画面几乎一样，再带是白占附件额度 */
    private val imagedFailures = HashSet<List<String>>()

    fun onRunStarted() {
        taskStart = null
        sessionLog = null
        processLogs = null
        imagedFailures.clear()
        runStart = scope.async(workers + io) {
            val evidenceStore = store()
            val session = latestSessionLog(evidenceStore).also { sessionLog = it }
            val logs = latestProcessLogs(evidenceStore).also { processLogs = it }
            TaskEvidence.captureStart(evidenceStore, runFiles(session, logs))
        }
    }

    fun onTaskStarted() {
        taskStart = scope.async(workers + io) {
            val evidenceStore = store()
            val session = sessionLog ?: latestSessionLog(evidenceStore)
            val logs = processLogs ?: latestProcessLogs(evidenceStore)
            TaskEvidence.captureStart(evidenceStore, taskFiles(session, logs))
        }
    }

    fun report(incident: Incident) {
        val failure = incident as? TaskFailure
        val start = when (incident) {
            // 任务失败只看这个任务期间的
            is TaskFailure -> taskStart.also { taskStart = null }
            // 触发日志一次一个文件，整份都是这次的
            is LaunchFailure -> scope.async(workers + io) {
                val trigger = if (incident.withBootLogs) {
                    withBootLogTails(store(), incident.logFile)
                } else {
                    wholeFile(incident.logFile)
                }
                val name = incident.daemonLog ?: return@async trigger
                val tail = pullDaemonLog() ?: return@async trigger
                withPulled(trigger, DiagnosticLog(name, "schedule_daemon", tail, tail.toByteArray().size.toLong()))
            }
            // 本地日志里没有 Shizuku 的死因
            is ShizukuDown -> null
            // 预加载不复用旧轮次的 runStart
            is StartFailure -> (if (incident.runId != null) runStart else null)
                ?: scope.async(workers + io) { preloadLogTails(store()) }
            // 进程死亡与调用卡死看整轮的
            else -> runStart
        }
        // null = 去取截图
        val noImages: AttachmentOutcome? = when {
            failure == null || !imagesAllowed() -> AttachmentOutcome.NotSelected
            !shouldSampleAttachment(failure.runId, failure.taskId.toLong(), attachmentSampleRate) ->
                AttachmentOutcome.NotSelected
            // 排在采样之后：没采到的那次不该挡住后面采到的
            !imagedFailures.add(failure.fingerprint) -> DUPLICATE
            else -> null
        }
        scope.launch(workers + io) {
            val evidence = try {
                collect(start, noImages)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Evidence(null, AttachmentOutcome.Omitted("build_failed", e.toString()))
            }
            // 用户在这当口关了遥测就不该再发
            ensureActive()
            withTimeoutOrNull(BEFORE_SEND_TIMEOUT_MS) {
                try {
                    beforeSend(incident)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    Timber.w(e, "[telemetry] 发送前准备失败")
                }
            }
            ensureActive()
            // 这里抛出去就是进程崩溃
            try {
                send(incident, evidence)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Timber.w(e, "[telemetry] 事件发送失败")
            }
        }
    }

    /** 等在途的取证与发送，超时不再等 */
    suspend fun awaitIdle(timeoutMs: Long) {
        withTimeoutOrNull(timeoutMs) { workers.children.toList().joinAll() }
    }

    fun cancelAll() {
        workers.cancel()
        workers = SupervisorJob()
        runStart = null
        taskStart = null
        sessionLog = null
        processLogs = null
        imagedFailures.clear()
    }

    private suspend fun collect(start: Deferred<EvidenceStart>?, noImages: AttachmentOutcome?): Evidence {
        val snapshot = start?.await() ?: return Evidence(null, AttachmentOutcome.NotSelected)
        // 遥测先于各处理器收到回调，等它们把那条出错日志落盘
        delay(LOG_SETTLE_MS)
        flushLogs()
        val evidenceStore = store()
        val resolved = withLatestRemoteLog(evidenceStore, snapshot)
        val logs = TaskEvidence.collectLogs(evidenceStore, resolved)
            .redacted(SecretRedaction.redactable(secrets()))
        val attachment = noImages ?: TaskEvidence.collectImages(evidenceStore, snapshot, encodeImage)
        return Evidence(logs, attachment)
    }

    private fun DiagnosticLogs.redacted(secrets: List<String>) = DiagnosticLogs(
        entries = entries.map {
            DiagnosticLog(it.source, it.kind, SecretRedaction.redact(it.content, secrets), it.rawBytes)
        },
        selectedRawBytes = selectedRawBytes,
        truncated = truncated,
        warnings = warnings,
    )

    private fun latestSessionLog(store: EvidenceStore): EvidenceFile? =
        store.list(LogCatalog.SESSION_DIR).orEmpty()
            .filter { it.startsWith(SESSION_LOG_PREFIX) }
            // 文件名里是 yyyyMMdd_HHmmss，字典序即时间序
            .maxOrNull()
            ?.let { EvidenceFile("${LogCatalog.SESSION_DIR}/$it", kind = "session", core = false) }

    internal companion object {
        private const val SESSION_LOG_PREFIX = "meow_log_"

        /** 进程 logcat 限额，防挤占 asst.log */
        private const val PROCESS_LOG_MAX_BYTES = 128L * 1024

        /** 会话日志按批落盘，周期不到 100ms */
        private const val LOG_SETTLE_MS = 500L

        /** 发送前刷新运行环境 tag 的上限，避免慢 IPC 拖住上报 */
        const val BEFORE_SEND_TIMEOUT_MS = 2_000L

        private val DUPLICATE = AttachmentOutcome.Omitted(
            "duplicate", "the same failure already carried a screenshot in this run"
        )

        val CORE_LOG = EvidenceFile(LogCatalog.ASST_LOG, kind = "maacore", core = true)
        val APP_LOG = EvidenceFile(LogCatalog.APP_ERROR_LOG, kind = "app", core = false)
        val CORE_PROCESS_LOG = EvidenceFile(
            LogCatalog.CORE_RECOVERED_LOG,
            kind = "core_logcat",
            core = false,
            maxBytes = PROCESS_LOG_MAX_BYTES,
        )
        private val CRASH_LOG = EvidenceFile(LogCatalog.CRASH_LOG, kind = "maacore", core = true)

        fun latestRemoteLog(store: EvidenceStore): EvidenceFile? =
            latestSlot(store, LogCatalog.REMOTE, "remote_logcat")

        /** worker 日志环里最新的一槽（logcat/core/core.log 只留给崩溃补写） */
        fun latestCoreSlot(store: EvidenceStore): EvidenceFile? =
            latestSlot(store, LogCatalog.CORE, "core_logcat")

        private fun latestSlot(store: EvidenceStore, ring: LogCatalog.Ring, kind: String): EvidenceFile? =
            store.list(ring.dir).orEmpty()
                .filter { ring.isSlot(it) }
                .map { EvidenceFile("${ring.dir}/$it", kind = kind, core = false, maxBytes = PROCESS_LOG_MAX_BYTES) }
                .filter { (store.length(it) ?: 0L) > 0L }
                .maxWithOrNull(compareBy<EvidenceFile> { store.lastModified(it) ?: 0L }.thenBy { it.path })

        /** worker 与提权进程日志环各自最新的一槽，开始时记下基线 */
        fun latestProcessLogs(store: EvidenceStore): List<EvidenceFile> =
            listOfNotNull(latestCoreSlot(store), latestRemoteLog(store))

        fun taskFiles(session: EvidenceFile?, processLogs: List<EvidenceFile> = emptyList()): List<EvidenceFile> =
            listOfNotNull(CORE_LOG, session, APP_LOG, CORE_PROCESS_LOG) + processLogs

        /** 基线长度记 0，取证时整份算新写的 */
        fun wholeFile(path: String) = EvidenceStart(
            files = listOf(EvidenceFile(path, kind = "schedule", core = false)),
            lengths = mapOf(path to 0L),
            images = null,
        )

        fun withPulled(snapshot: EvidenceStart, log: DiagnosticLog) = EvidenceStart(
            files = snapshot.files,
            lengths = snapshot.lengths,
            images = snapshot.images,
            applyPrelude = snapshot.applyPrelude,
            pulled = snapshot.pulled + log,
        )

        /** 不分轮次，只取最近一段 */
        val BOOT_LOGS = listOf(
            EvidenceFile("service_bind_debug.log", kind = "boot", core = false),
        ) + RemoteRuntimePaths.RUNTIME_LOG_NAMES.map {
            EvidenceFile(it, kind = "boot", core = true)
        }
        const val BOOT_LOG_TAIL_BYTES = 8L * 1024
        const val PRELOAD_LOG_TAIL_BYTES = 16L * 1024

        private fun tailLengths(
            store: EvidenceStore,
            files: List<EvidenceFile>,
            tailBytes: Long,
        ): Map<String, Long> = files.mapNotNull { file ->
            store.length(file)?.let { file.path to (it - tailBytes).coerceAtLeast(0) }
        }.toMap()

        /** 补收中途起写或轮转后的最新提权日志槽 */
        private fun withLatestRemoteLog(store: EvidenceStore, snapshot: EvidenceStart): EvidenceStart {
            val coreIdx = snapshot.files.indexOf(CORE_PROCESS_LOG)
            if (coreIdx < 0) return snapshot
            val extra = listOfNotNull(latestCoreSlot(store), latestRemoteLog(store))
                .filter { latest -> snapshot.files.none { it.path == latest.path } }
            if (extra.isEmpty()) return snapshot
            val files = snapshot.files.toMutableList().apply { addAll(coreIdx + 1, extra) }
            return EvidenceStart(files, snapshot.lengths, snapshot.images, snapshot.applyPrelude, snapshot.pulled)
        }

        /** 基线往回退一段，取证时这一段就算新写的 */
        fun withBootLogTails(store: EvidenceStore, triggerLog: String): EvidenceStart {
            val trigger = wholeFile(triggerLog)
            val extra = BOOT_LOGS + listOfNotNull(CORE_PROCESS_LOG) + latestProcessLogs(store)
            return EvidenceStart(
                files = trigger.files + extra,
                lengths = trigger.lengths + tailLengths(store, extra, BOOT_LOG_TAIL_BYTES),
                images = null,
                applyPrelude = false,
            )
        }

        fun preloadLogTails(store: EvidenceStore): EvidenceStart {
            val files = listOf(CRASH_LOG) + BOOT_LOGS + listOfNotNull(CORE_PROCESS_LOG) +
                latestProcessLogs(store) + listOfNotNull(CORE_LOG, APP_LOG)
            return EvidenceStart(
                files = files,
                lengths = tailLengths(store, files, PRELOAD_LOG_TAIL_BYTES),
                images = null,
                applyPrelude = false,
            )
        }

        /** Core 的崩溃现场、启动诊断与双子进程日志排在前面，免得被大日志挤掉 */
        fun runFiles(session: EvidenceFile?, processLogs: List<EvidenceFile> = emptyList()): List<EvidenceFile> =
            listOf(CRASH_LOG) + BOOT_LOGS + listOfNotNull(CORE_PROCESS_LOG) + processLogs +
                listOfNotNull(CORE_LOG, session, APP_LOG)
    }
}

/**
 * 失败事件带出错截图的比例；事件本身与日志不受它影响
 *
 * 正式版量大，按附件额度抽样；预发布版与本地构建用户少，问题多数只出现一两次，抽样会让大半问题没图
 */
internal fun failureAttachmentSampleRate(versionName: String, debug: Boolean): Double =
    if (!debug && STABLE_VERSION.matches(versionName)) STABLE_ATTACHMENT_SAMPLE_RATE else 1.0

/** 附件额度每月 10 GB：按 2 万日活、每人每天两轮、每轮 0.35 条失败估，全带一个月要 20 GB 上下 */
private const val STABLE_ATTACHMENT_SAMPLE_RATE = 0.2

/** 正式版的版本名只有三段数字，预发布版带 `-beta.1` 这类后缀 */
private val STABLE_VERSION = Regex("""\d+\.\d+\.\d+""")

/** 按轮次与任务算哈希而不是掷随机数：同一个失败无论重算几次结论都一样 */
internal fun shouldSampleAttachment(runId: String, taskId: Long, sampleRate: Double): Boolean {
    if (sampleRate <= 0.0) return false
    if (sampleRate >= 1.0) return true
    val digest = MessageDigest.getInstance("SHA-256").apply {
        update("maameow-failure-attachment-v1:".toByteArray(Charsets.UTF_8))
        update(runId.toByteArray(Charsets.UTF_8))
        update(ByteBuffer.allocate(Long.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN).putLong(taskId).array())
    }.digest()
    val bucket = ByteBuffer.wrap(digest, 0, Long.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN).long
    // 无符号 64 位落到 [0, 1)
    return bucket.toULong().toDouble() / ULong.MAX_VALUE.toDouble() < sampleRate
}
