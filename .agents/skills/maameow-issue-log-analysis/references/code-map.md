# Code Map (MaaMeow + MaaCore / MaaFramework)

## MaaMeow 应用与提权代码（当前仓库）

路径相对 `app/src/main/java/com/aliothmoon/maameow/`（`native/` 指 `app/src/main/native/`）。以下为当前主线；≤ `v0.29.x` 的 JNA 架构（`MaaCoreManager`、`DriverClass`、`CoreDataDir`、`LogcatCaptureServiceImpl` 等）已删除，查旧版用 `git show <tag>:<path>`。

| 代码区域 | 关键文件 | 作用 |
|---|---|---|
| 任务参数与预检 | `data/model/*Config.kt`（`toTaskParams()`）、`domain/usecase/AnalyzeTaskChainUseCase.kt`、`PrepareTaskStartUseCase.kt` | 配置转 MaaCore JSON、启动前校验与引导 |
| 任务编排与生命周期 | `domain/service/MaaCompositionService.kt`、`TaskEndRegistry.kt`、`TaskExecutionService.kt`、`SpecialUseFgsGate.kt` | 完整执行状态机、`meow_log` footer status、任务结束关游戏/熄屏、FGS 保活与降级 |
| 运行监控 | `domain/service/AppWatchdog.kt`、`remote/internal/{ProcessLiveness,StaleFrameGuard,GameFpsMonitor}.kt` | 游戏存活/漂移看门狗、停帧刷黑、帧率监控 |
| 进程退出取证 | `data/log/{ProcessExitRecorder,ProcessExitLog,CrashLogRecovery}.kt`、`remote/internal/{ProcessExitQuery,SystemLogDump}.kt` | `ApplicationExitInfo` 采集、去重、AOSP/MIUI/vivo 强停识别与死因归类、App ANR 栈、进程异常死亡后从系统 logcat 补抓崩溃栈 |
| MaaCore worker | `core/{CoreWorkerManager,OutputMirror}.kt`、`remote/worker/{CoreHostImpl,WorkerCoreService,CoreEventLog,CoreWire}.kt`、`bridge/WorkerHostLib.java`、`domain/models/{WorkerExit,WorkerStartException}.kt`、`native/worker/{host,maaworker,proxy}/`、`native/worker/worker_proto.h` | spawn、心跳与崩溃看门狗、`waitpid` 退出归因、ctrl 转发、seq 事件补齐、asst/调试产物镜像、MaaCore C API |
| 资源加载与 VFS | `domain/service/MaaResourceLoader.kt`、`data/core/CoreMountPlanner.kt`、`data/resource/MaaFileSystem.kt`、`native/worker/proxy/{vfs_table,vfs_hooks}.cpp`、`native/pak/` | 挂载表、`LoadResource` 层序、worker 重启与热更进程内重载、`/maa_vfs` libc hook、MAAPAK 读取 |
| 回调分发 | `maa/callback/MaaCallbackDispatcher.kt`、`ConnectionInfoHandler.kt`、`SubTaskHandler.kt`、`TaskChainHandler.kt`、`TaskChainStatusTracker.kt` | 路由 `AsstMsg`、生成用户日志、回调日志过滤（`CallbackLogPolicy`） |
| 提权服务入口 | `remote/RemoteServiceImpl.kt` | AIDL 入口、`setup`、`getCoreHost()`、`startGameOnDisplay`（拉起游戏后等新帧 5000 ms）、导出补充（`readRuntimeLogTail`、`dumpAvcDenied`） |
| 虚拟屏与电源 | `remote/internal/{BackgroundDisplay,VirtualDisplayManager,VdmDisplayController,PrimaryDisplayManager,PowerController,ActivityUtils}.kt` | Legacy（`vd.tier`）/ VDM 双后端、独立电源组唤醒与保活、硬件熄屏、拉起/拉回游戏 |
| 实验室特性 | `domain/models/LabFeature.kt`（注册表）、`data/preferences/LabSettingsManager.kt`、`manager/{LabRemoteSync,PrimaryScreenKeepOnSync}.kt`、`remote/internal/{RemoteLabFlags,TouchDisableModeGuard}.kt`、`PowerController.shouldPreventPrimaryDim` | 开关存储与适用性过滤、提权侧同步（`setLabFlags`）、小米主屏防变暗、荣耀/华为防误触压制与恢复 |
| 唤醒解锁 | `remote/internal/{WakeUnlockController,WakeKeyguardSupport,UnlockGestureReplay,WakeTrace}.kt`、`domain/launch/WakeDiagnosis.kt` | 提权侧一次性唤醒/PIN/手势解锁与拉起界面、诊断耗时记录 |
| 帧与输入 | `bridge/NativeBridgeLib.java`、`maa/InputControlUtils.java`、`native/bridge*.{cpp,h}`、`native/bridge_shm.h`、`native/worker/maaworker/frame_bridge.cpp` | `libbridge.so` 帧捕获写共享内存三槽、预览、输入注入；worker 侧给 ControlUnit 的导出（`GetLockedPixels` / `DispatchInputMessage`）与 `START_GAME` 转发 |
| 进程拉起与绑定 | `manager/{RemoteServiceManager,ProcessServiceConnectorBackend,ShizukuSpawner,SuSpawner,RemoteAccessCoordinator}.kt`、`root/`、`native/launcher.c` | 绑定状态机、卡死自动重启（`callOrRestart`/`RemoteCallStuckException` 带线程栈）、残留清理、launcher 降权与 binder 回投 |
| 诊断与日志落盘 | `utils/log/{LogCatalog,AppLogTree,NativeLogLib}`、`native/meowlog/meowlog.cpp`、`root/RemoteLogBootstrap.java`、`data/log/ApplicationLogWriter.kt`、`manager/ServiceBootLogger.kt`、`remote/RemoteBootTrace.kt`、`domain/service/MaaSessionLogger.kt`、`utils/CrashHandler.kt` | 日志名登记、liblog 钩子与日志环、`error.log`、`logcat/{remote,core}`、`service_bind_debug.log`、`[BOOT]` 阶段、`meow_log`、`crash_logs/` |
| 日志导出 | `domain/service/{LogExportService,LogExportCollector}.kt`、`data/preferences/AppSettingsSnapshot.kt`、`constant/LogConfig.kt` | ZIP 打包/预算裁剪、`device_info.txt`、`app_settings.txt`、`remote/` 补充、`maacore_crash.log` |
| 定时与触发流水线 | `domain/launch/LaunchPipeline.kt`、`schedule/service/{ScheduleTriggerLogger,ScheduleAlarmManager,ScheduleFailureReporter,ShizukuDownMonitor}.kt`、`schedule/model/ExecutionResult.kt` | 定时/外部触发、黑名单、漏触发补记、Shizuku 掉线监控 |
| 遥测与事后取证 | `telemetry/{TelemetryController,RunTracer,IncidentReporter,TaskEvidence,TaskFailure,ServiceDeathForensics,TelemetryCoreExit,TelemetryAnr,TelemetryFgs,TelemetryRoute,TelemetryShizuku}.kt` | Sentry 事件/附件、服务死后补取系统 logcat、worker 退出标签（`core_exit.*`）、ANR/FGS/路由标签 |
| 预览与浮窗 | `presentation/view/background/BackgroundTaskView.kt`、`presentation/viewmodel/{BackgroundTaskViewModel,PreviewSurfaceHandover}.kt`、`overlay/OverlayController.kt` | 预览 Surface 交接与生命周期、浮窗控制 |

---

## 上游源码获取与索引（MaaCore & MaaFramework）

本仓库**不包含** MaaCore / MaaFramework C++ 源码（由 `scripts/setup_maa_core.py` 下载预编译 so 与资源；其中 `libMaaAndroidNativeControlUnit.so` 默认固定在 `DEFAULT_MAAFW_TAG` = `v5.15.0`）。

查阅优先级：
1. **先读 `asst.log` / `asst.bak.log`**，多数问题无需碰上游源码。
2. **已有本地副本直接复用**（工作区或用户提供的路径），先 `git describe --tags` 确认版本。
3. **轻量查阅**：GitHub blob `https://github.com/MaaAssistantArknights/MaaAssistantArknights/blob/<ref>/src/MaaCore/...`。
4. **必要时浅克隆**（放到 `.cache/` 下勿提交，无网络/磁盘权限则跳过说明）：

```bash
git clone --depth 1 --filter=blob:none --sparse \
  https://github.com/MaaAssistantArknights/MaaAssistantArknights.git \
  .cache/MaaAssistantArknights
cd .cache/MaaAssistantArknights
git sparse-checkout set src/MaaCore
# 对齐 device_info.txt 的 Core 版本：
# git fetch --depth 1 origin tag <tag> && git checkout <tag>
```

### MaaCore 关键路径（相对 `src/MaaCore`）

| 代码区域 | 关键文件 | 作用 |
|---|---|---|
| 日志系统 | `Utils/Logger.hpp` | 日志格式、`asst.log` 路径与 64MB 轮转 |
| 消息定义 | `Common/AsstMsg.h` | `AsstMsg` 枚举与回调类型 |
| 实例管理 | `Assistant.h/cpp` | 任务队列、回调路由、`working_proc` 失败存图 |
| 任务基类与状态机 | `Task/AbstractTask.cpp`、`Task/ProcessTask.cpp` | 任务生命周期、状态机识别与重试 |
| 接口任务 | `Task/InterfaceTask.cpp`、`Task/Interface/`（含 `StartUpTask.cpp`、`CloseDownTask.cpp`） | 各任务入口、参数校验（`AppendTask` 拒绝看这里）、`save_fail_img` |
| 业务任务 | `Task/Fight/`、`Task/Infrast/`、`Task/Roguelike/`、`Task/Miscellaneous/`（含 `StartGameTaskPlugin.cpp`、`AccountSwitchTask`、`AutoRecruitTask`）、`Task/Reclamation/`、`Task/SSS/`、`Task/MiniGame/` | 战斗、基建、肉鸽、启动/切号、公招、生息演算、保全、小游戏 |
| 控制器（Android 原生） | `Controller/MaaFwAndroidNativeController.cpp` | 对接 `libMaaAndroidNativeControlUnit.so`（`connect`、`screencap`、`start_game`、`click` 等） |
| 资源加载 | `Config/ResourceLoader.cpp`、`Config/TemplResource.cpp`、`Config/TaskData.cpp` | 资源、模板、任务数据加载 |

### MaaFramework 控制单元（仅排 `START_GAME` / `force_stop` / 桥接调用时查）

- 上游：`https://github.com/MaaXYZ/MaaFramework` → `source/MaaAndroidNativeControlUnit/`（`API/AndroidNativeControlUnitAPI.cpp`、`Manager/AndroidNativeControlUnitMgr.cpp`），负责解析 `config`（`library_path`、`screen_resolution`、`display_id`、`force_stop`）并调用 `library_path` 指向的 `libmaaworker.so` 导出（旧版为 `libbridge.so`）。默认版本固定在 `setup_maa_core.py` 的 `DEFAULT_MAAFW_TAG`，v5.16+ 依赖 MaaFramework 自带的 `libMaaUtils.so`，用 MAA 的那份会 dlopen 失败。
