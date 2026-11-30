package com.aliothmoon.maameow.domain.service.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import com.aliothmoon.maameow.BuildConfig
import com.aliothmoon.maameow.R
import com.aliothmoon.maameow.core.MaaCoreProcessManager
import com.aliothmoon.maameow.data.achievement.AchievementEvents
import com.aliothmoon.maameow.data.achievement.AchievementRepository
import com.aliothmoon.maameow.data.api.CdkRequiredException
import com.aliothmoon.maameow.data.api.HttpClientHelper
import com.aliothmoon.maameow.data.api.MirrorChyanApiClient
import com.aliothmoon.maameow.data.api.MirrorChyanBizException
import com.aliothmoon.maameow.data.config.MaaPathConfig
import com.aliothmoon.maameow.data.datasource.AppDownloader
import com.aliothmoon.maameow.data.datasource.ResourceDownloader
import com.aliothmoon.maameow.data.datasource.ResourcePackRepacker
import com.aliothmoon.maameow.data.datasource.update.GitHubAppDownloadUrlResolver
import com.aliothmoon.maameow.data.datasource.update.GitHubResourceDownloadUrlResolver
import com.aliothmoon.maameow.data.datasource.update.MirrorChyanAppDownloadUrlResolver
import com.aliothmoon.maameow.data.datasource.update.MirrorChyanResourceDownloadUrlResolver
import com.aliothmoon.maameow.data.model.update.UpdateChannel
import com.aliothmoon.maameow.data.model.update.UpdateCheckResult
import com.aliothmoon.maameow.data.model.update.UpdateError
import com.aliothmoon.maameow.data.model.update.UpdateError.MirrorchyanBizError
import com.aliothmoon.maameow.data.model.update.UpdateProcessState
import com.aliothmoon.maameow.data.model.update.UpdateSource
import com.aliothmoon.maameow.data.preferences.AppSettingsManager
import com.aliothmoon.maameow.domain.service.CoreFilesGate
import com.aliothmoon.maameow.domain.service.MaaResourceLoader
import com.aliothmoon.maameow.domain.service.update.checker.AppVersionChecker
import com.aliothmoon.maameow.domain.service.update.checker.ResourceVersionChecker
import com.aliothmoon.maameow.domain.service.update.resolver.AppDownloadUrlResolver
import com.aliothmoon.maameow.data.resource.MaaFileSystem
import com.aliothmoon.maameow.domain.service.update.resolver.ResourceDownloadUrlResolver
import com.aliothmoon.maameow.utils.i18n.LocalizedException
import com.aliothmoon.maameow.utils.i18n.resolve
import com.aliothmoon.maameow.utils.i18n.uiTextOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 更新服务 — 直接编排版本检查、下载链接解析、下载安装全流程
 */
class UpdateService(
    private val context: Context,
    apiClient: MirrorChyanApiClient,
    appSettingsManager: AppSettingsManager,
    httpClient: HttpClientHelper,
    private val appVersionChecker: AppVersionChecker,
    private val resourceVersionChecker: ResourceVersionChecker,
    private val appDownloader: AppDownloader,
    private val resourceDownloader: ResourceDownloader,
    private val repacker: ResourcePackRepacker,
    private val pathConfig: MaaPathConfig,
    private val fileSystem: MaaFileSystem,
    private val coreProcessManager: MaaCoreProcessManager,
    private val resourceLoader: MaaResourceLoader,
    private val achievementRepository: AchievementRepository,
    private val coreFiles: CoreFilesGate,
) {
    private val appDownloadResolvers: Map<UpdateSource, AppDownloadUrlResolver> = mapOf(
        UpdateSource.MIRROR_CHYAN to MirrorChyanAppDownloadUrlResolver(
            apiClient,
            appSettingsManager
        ),
        UpdateSource.GITHUB to GitHubAppDownloadUrlResolver(httpClient)
    )

    private val resourceDownloadResolvers: Map<UpdateSource, ResourceDownloadUrlResolver> = mapOf(
        UpdateSource.MIRROR_CHYAN to MirrorChyanResourceDownloadUrlResolver(
            apiClient,
            appSettingsManager
        ),
        UpdateSource.GITHUB to GitHubResourceDownloadUrlResolver()
    )

    // ==================== App 更新 ====================

    private val appDownloading = AtomicBoolean(false)

    @Volatile
    private var appDownloadJob: Job? = null

    private val _appProcessState = MutableStateFlow<UpdateProcessState>(UpdateProcessState.Idle)
    val appProcessState: StateFlow<UpdateProcessState> = _appProcessState.asStateFlow()

    suspend fun checkAppUpdate(channel: UpdateChannel = UpdateChannel.STABLE): UpdateCheckResult {
        return appVersionChecker.check(BuildConfig.VERSION_NAME, channel)
    }

    suspend fun downloadApp(
        source: UpdateSource,
        version: String,
        channel: UpdateChannel = UpdateChannel.STABLE
    ): Result<Unit> {
        if (!appDownloading.compareAndSet(false, true)) {
            return Result.success(Unit)   // 已在进行中，幂等跳过
        }
        appDownloadJob = currentCoroutineContext().job
        try {
            Timber.i(
                "downloadApp start: source=%s, version=%s, channel=%s",
                source,
                version,
                channel
            )
            _appProcessState.value = UpdateProcessState.Downloading(
                0,
                context.getString(R.string.update_preparing_download),
                0L,
                0L
            )

            val resolver = appDownloadResolvers[source]
                ?: return failApp(
                    UpdateError.UnknownError(
                        uiTextOf(
                            R.string.update_error_unsupported_source,
                            source
                        )
                    )
                )

            val url = resolver.resolve(version, channel).getOrElse { e ->
                // 兜底：解析器吞了取消也不按失败处理
                currentCoroutineContext().ensureActive()
                val error = mapToUpdateError(e)
                _appProcessState.value = UpdateProcessState.Failed(error)
                achievementRepository.report {
                    event = AchievementEvents.UPDATE_FAILED
                    payload(updateAchievementPayload(kind = "app", source = source, error = error))
                    "channel" to channel.name
                }
                return Result.failure(e)
            }
            Timber.i("downloadApp resolved URL: host=%s", safeHost(url))
            val result = downloadAndInstallApp(url, version)
            achievementRepository.report {
                event =
                    if (result.isSuccess) AchievementEvents.UPDATE_COMPLETED else AchievementEvents.UPDATE_FAILED
                "kind" to "app"
                "source" to source.name
                "channel" to channel.name
                "version" to version
            }
            return result
        } catch (e: CancellationException) {
            // 取消不算失败，不弹错误弹窗也不上报成就
            Timber.i("downloadApp canceled")
            _appProcessState.value = UpdateProcessState.Idle
            throw e
        } finally {
            appDownloadJob = null
            appDownloading.set(false)
        }
    }

    /** 必须 join：不然紧接着换源重下会撞上 [appDownloading] 幂等门被静默跳过 */
    suspend fun cancelAppDownload() {
        appDownloadJob?.cancelAndJoin()
    }

    fun resetAppProcess() {
        _appProcessState.value = UpdateProcessState.Idle
    }

    private suspend fun downloadAndInstallApp(url: String, version: String): Result<Unit> {
        val cached = appDownloader.getCachedApk(version)
        if (cached != null) {
            Timber.i("APK already cached: ${cached.name}, skipping download")
            return doInstallApp(cached)
        }

        appDownloader.cleanOldApks(version)

        val downloadResult = appDownloader.downloadToTempFile(url, version) { progress ->
            _appProcessState.value = UpdateProcessState.Downloading(
                progress = progress.progress,
                speed = progress.speed,
                downloaded = progress.downloaded,
                total = progress.total
            )
        }

        val apkFile = downloadResult.getOrElse { e ->
            _appProcessState.value =
                UpdateProcessState.Failed(mapToUpdateError(e))
            return Result.failure(e)
        }

        // 卡在「下完了还没装」的缝里被取消，别再弹安装界面
        currentCoroutineContext().ensureActive()

        return doInstallApp(apkFile)
    }

    private fun doInstallApp(apkFile: File): Result<Unit> {
        _appProcessState.value = UpdateProcessState.Installing
        return try {
            installApk(apkFile)
            _appProcessState.value = UpdateProcessState.Success
            Result.success(Unit)
        } catch (e: Exception) {
            Timber.e(e, "Failed to install APK")
            _appProcessState.value =
                UpdateProcessState.Failed(
                    UpdateError.UnknownError(
                        uiTextOf(
                            R.string.update_error_install_failed,
                            e.message?.takeIf { it.isNotBlank() }
                                ?: context.getString(R.string.update_error_unknown)
                        )
                    )
                )
            Result.failure(e)
        }
    }

    private fun installApk(apkFile: File) {
        val uri: Uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(intent)
    }

    private fun failApp(error: UpdateError): Result<Unit> {
        _appProcessState.value = UpdateProcessState.Failed(error)
        return Result.failure(Exception(error.text.resolve(context)))
    }

    // ==================== 资源更新 ====================

    private val resourceDownloading = AtomicBoolean(false)

    @Volatile
    private var resourceDownloadJob: Job? = null

    // 下载完的应用要等任务结束，不随调用方取消
    private val applyScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _resourceProcessState =
        MutableStateFlow<UpdateProcessState>(UpdateProcessState.Idle)
    val resourceProcessState: StateFlow<UpdateProcessState> = _resourceProcessState.asStateFlow()

    suspend fun checkResourceUpdate(currentVersion: String): UpdateCheckResult {
        return resourceVersionChecker.check(currentVersion)
    }

    suspend fun downloadResource(
        source: UpdateSource,
        currentVersion: String,
        target: File
    ): Result<Unit> {
        if (!resourceDownloading.compareAndSet(false, true)) {
            return Result.success(Unit)   // 已在进行中，幂等跳过
        }
        resourceDownloadJob = currentCoroutineContext().job
        // 交给 applyScope 后由它释放 resourceDownloading
        var handedOff = false
        try {
            Timber.i("downloadResource start: source=%s", source)
            _resourceProcessState.value = UpdateProcessState.Downloading(
                0,
                context.getString(R.string.update_preparing_download),
                0L,
                0L
            )

            val resolver = resourceDownloadResolvers[source]
                ?: return failResource(
                    UpdateError.UnknownError(
                        uiTextOf(
                            R.string.update_error_unsupported_source,
                            source
                        )
                    )
                )

            val resolved = resolver.resolveDownload(currentVersion).getOrElse { e ->
                currentCoroutineContext().ensureActive()
                val error = mapToUpdateError(e)
                _resourceProcessState.value = UpdateProcessState.Failed(error)
                achievementRepository.report {
                    event = AchievementEvents.UPDATE_FAILED
                    payload(
                        updateAchievementPayload(
                            kind = "resource",
                            source = source,
                            error = error,
                        ),
                    )
                }
                return Result.failure(e)
            }
            Timber.i(
                "downloadResource resolved URL: host=%s incremental=%s",
                safeHost(resolved.url),
                resolved.incremental,
            )
            val zip = downloadResourceZip(resolved.url)
                .getOrElse { return reportResource(source, Result.failure(it)) }
            resourceDownloadJob = null
            handedOff = true
            return applyScope.async {
                try {
                    reportResource(source, applyResource(zip, target, resolved.incremental))
                } finally {
                    resourceDownloading.set(false)
                }
            }.await()
        } catch (e: CancellationException) {
            if (handedOff) {
                Timber.i("downloadResource caller left, apply continues")
            } else {
                Timber.i("downloadResource canceled")
                _resourceProcessState.value = UpdateProcessState.Idle
            }
            throw e
        } finally {
            if (!handedOff) {
                resourceDownloadJob = null
                resourceDownloading.set(false)
            }
        }
    }

    private suspend fun reportResource(source: UpdateSource, result: Result<Unit>): Result<Unit> {
        achievementRepository.report {
            event = if (result.isSuccess) AchievementEvents.UPDATE_COMPLETED else AchievementEvents.UPDATE_FAILED
            "kind" to "resource"
            "source" to source.name
        }
        return result
    }

    /** 同 [cancelAppDownload] */
    suspend fun cancelResourceDownload() {
        resourceDownloadJob?.cancelAndJoin()
    }

    fun resetResourceProcess() {
        _resourceProcessState.value = UpdateProcessState.Idle
    }

    private suspend fun downloadResourceZip(url: String): Result<File> {
        val downloadResult = resourceDownloader.downloadToTempFile(url) { progress ->
            _resourceProcessState.value = UpdateProcessState.Downloading(
                progress = progress.progress,
                speed = progress.speed,
                downloaded = progress.downloaded,
                total = progress.total
            )
        }

        val tempFile = downloadResult.getOrElse { e ->
            _resourceProcessState.value =
                UpdateProcessState.Failed(mapToUpdateError(e))
            return Result.failure(e)
        }

        // 同理，取消卡在解压前就别再动资源目录
        if (!currentCoroutineContext().isActive) {
            tempFile.delete()
            throw CancellationException("resource download canceled")
        }
        return Result.success(tempFile)
    }

    private suspend fun applyResource(zip: File, target: File, incremental: Boolean): Result<Unit> {
        val applyResult = try {
            // 锁外完成耗时差分重打包（生成同目录 .tmp 文件），不阻塞正在启动或运行中的任务
            _resourceProcessState.value = UpdateProcessState.Extracting(0, 0, 0)
            val stagedResult = repacker.stageFromZip(
                zipFile = zip,
                outPackFile = target,
                baseMeta = fileSystem.baseFileMeta(),
                prevOverlayPackFile = target.takeIf { it.isFile },
                incremental = incremental,
                onProgress = { progress ->
                    _resourceProcessState.value = UpdateProcessState.Extracting(
                        progress = progress.progress,
                        current = progress.current,
                        total = progress.total,
                    )
                },
            )
            stagedResult.mapCatching { staged ->
                try {
                    _resourceProcessState.value = UpdateProcessState.Deferred
                    // 锁内仅执行毫秒级原子文件替换与快照递增；是否重启 :maacore 由 MaaResourceLoader 统一判定
                    coreFiles.whenIdle {
                        repacker.commitStagedPack(staged.stagedFile, target, staged.result)
                        fileSystem.reloadOverlay()
                    }
                    Timber.i(
                        "Resource update pack applied: version=%s written=%d skipped=%d whiteouts=%d",
                        staged.result.version,
                        staged.result.writtenEntries,
                        staged.result.skippedUnchanged,
                        staged.result.whiteoutCount,
                    )
                    staged.result.writtenEntries
                } finally {
                    runCatching { staged.stagedFile.delete() }
                }
            }
        } finally {
            zip.delete()
        }

        return applyResult.fold(
            onSuccess = {
                _resourceProcessState.value = UpdateProcessState.Success
                Timber.i("Resource update completed")
                Result.success(Unit)
            },
            onFailure = { e ->
                _resourceProcessState.value =
                    UpdateProcessState.Failed(
                        UpdateError.UnknownError(uiTextOf(R.string.update_error_extract_failed))
                    )
                Result.failure(e)
            }
        )
    }

    /** 清除普通资源更新叠加包并重启 :maacore 恢复内置基线，不影响 maa.plus 热更缓存 */
    suspend fun resetResourceOverlay() = withContext(Dispatchers.IO) {
        coreFiles.whenIdle {
            fileSystem.clearOverlay()
            runCatching { coreProcessManager.restartProcess() }
                .onFailure { Timber.w(it, "restart :maacore during resource reset failed") }
            resourceLoader.reset()
        }
    }

    private fun failResource(error: UpdateError): Result<Unit> {
        _resourceProcessState.value = UpdateProcessState.Failed(error)
        return Result.failure(Exception(error.text.resolve(context)))
    }

    // ==================== 工具方法 ====================

    private fun mapToUpdateError(e: Throwable): UpdateError = when (e) {
        is CdkRequiredException -> UpdateError.CdkRequired
        is LocalizedException -> UpdateError.UnknownError(e.uiText)
        is MirrorChyanBizException -> e.toUpdateError()
        else -> UpdateError.NetworkError(e.message)
    }

    private fun updateAchievementPayload(
        kind: String,
        source: UpdateSource,
        error: UpdateError? = null,
    ): Map<String, String> {
        val base = mutableMapOf("kind" to kind, "source" to source.name)
        if (source == UpdateSource.MIRROR_CHYAN && error.isCdkError()) {
            base["errorType"] = "CDK"
        }
        return base
    }

    private fun UpdateError?.isCdkError(): Boolean = when (this) {
        UpdateError.CdkRequired,
        MirrorchyanBizError.KeyExpired,
        MirrorchyanBizError.KeyInvalid,
        MirrorchyanBizError.ResourceQuotaExhausted,
        MirrorchyanBizError.KeyMismatched,
        MirrorchyanBizError.KeyBlocked -> true

        else -> false
    }

    private fun safeHost(url: String): String {
        if (url.isBlank()) return "<blank>"
        return runCatching { url.toUri().host ?: "<no-host>" }.getOrDefault("<invalid>")
    }
}
