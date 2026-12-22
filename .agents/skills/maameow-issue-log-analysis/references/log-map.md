# Log Map & High-Value Signals

zip 内路径相对外置 `Android/data/<pkg>/files/Maa/debug/`（`LogCatalog` 登记全部日志名）。另有导出时生成或从别处补进的根级条目：`device_info.txt`、`app_settings.txt`、`properties.txt`、`export_skipped.txt`、`maacore_crash.log`、`remote/`。

三个进程各写各的：
- **App 进程**：`error_logs/`、`gui/`、`schedule/`、`crash_logs/`、`service_bind_debug.log`，并把 worker 输出镜像成 `asst.log` / `asst.bak.log` 与 `interface/` 等调试产物。
- **提权进程**（Shizuku / Root 起的 `app_process`，uid 2000）：`logcat/remote/remote.N.log`。
- **MaaCore worker**（`libmaacore_worker.so`，提权进程的子进程，uid 2000）：`logcat/core/core.N.log`；MaaCore 自己写 asst 两槽与 `crash.log`。

**以上为 `v0.30.0-beta.1` 起的布局**。先看 `device_info.txt`：有 `Work Dir` 行是新布局，有 `Core Dir` 行是旧布局（≤ `v0.29.x`），按下面的「旧版布局」读。

## 旧版布局（≤ `v0.29.x`，MaaCore 经 JNA 跑在提权进程内）

- `device_info.txt` 的 `Core Dir`：`APP_DIR`（默认，App 与 core 共用外置 `Maa/`）或 `LOCAL_TMP`（core 在 `/data/local/tmp/maameow`，下文 core 侧文件全在 zip 的 `remote/` 前缀下，导出时提权服务不在线则整体缺失）。
- `logcat/core/logcat_*.log` = **提权进程**（含 MaaCore JNA 调用返回值、`DriverClass`），`logcat/app/logcat_*.log` = App 进程；由独立 logcat 提权进程按 pid 抓取，**仅 `debugMode` 下才有**，单次 16 MB 分两段（`.1.log` 较早）。
- `service_boot_debug.log`（core 侧，`<epochMs>  STAGE  msg`）：`CTOR_START → CTOR_DONE → SETUP_BEGIN → SETUP_XMSF_RESTORED → MAA_LOAD_BEGIN → MAA_LOAD_OK → SETUP_DONE`；失败 `SETUP_USER_DIR_INACCESSIBLE`、`MAA_LOAD_FAIL`（JNA 加载 `libMaaCore.so` 失败）。
- `error.log`：`[yyyy-MM-dd HH:mm:ss.SSS (+0800)] [LEVEL] [Tag] ...`，`.1`~`.4` 轮转；特有关键字 `Remote setup failed: <code>`（如 `USER_DIR_INACCESSIBLE`：部分 Android 11 ROM shell 读不了 `Android/data`，切 `LOCAL_TMP` 可解；分身/多用户不支持）、`Core data prepare failed`（`LOCAL_TMP` 推文件失败）。
- MaaCore `crash.log` 以原名入包；`asst.log` 的 `[Px<pid>]` = `SERVICE_PID`；没有 worker 相关日志，MaaCore 崩溃即提权进程死亡。
- 首帧等待在 `DriverClass.awaitFirstFrame()`（5000 ms，`logcat/core` 有 `DriverClass: awaitFirstFrame timed out after 5000ms`）。

## 导出筛选与预算（`LogExportCollector` / `LogConfig`）

- `gui/`、`schedule/`、`error_logs/`、`crash_logs/`、`logcat/`：仅导出近 **7 天**修改过的文件（`EXPORT_ROLLING_LOG_DAYS`）。各日志的最新段必收，旧段从新到旧装入，压缩后超过 **18 MB**（`EXPORT_MAX_LOG_COMPRESSED_BYTES`）的记入 `export_skipped.txt`。
- 截图（`.png` / `.jpg` / `.jpeg`）：仅导出近 **14 天**（`EXPORT_SCREENSHOT_DAYS`），排在最后按 **24 MB** 总包体预算（`EXPORT_MAX_ZIP_BYTES`）各目录轮流出最新一张；超预算或不可读的记入 `export_skipped.txt`。
- `asst.log`、`asst.bak.log` 及其它不在滚动目录里的文件全带，不受 7 天窗口裁剪。导出前会先 flush App 日志与 worker 输出镜像。

---

## 各日志文件详解

### `device_info.txt` & `app_settings.txt`（导出时快照）

每次导出由 `LogExportService` 生成。**注意它是导出时刻的快照，不保证等于事发时的版本或设置。**

- **`device_info.txt` 字段**：
  - `Version`（`name (code)`）、`Build Type`、`Telemetry ID`（= Sentry `user.id`）
  - `Device`、`Android`（含 API）、`Security`（安全补丁）、`ABI`
  - `Core`（MaaCore 版本）、`Resource`（`<资源版本> (overlay=<bool>)`，overlay = 有无设备端资源更新包）、`Client`、`Work Dir`（外置 `Maa/` 根）、`Game`（包名与版本，未安装写 `not installed`）
  - `Run Mode`：`<FOREGROUND|BACKGROUND> / <后台分辨率> / forceFullscreen=<bool>`
  - `Startup`（Shizuku / Root）、`Shizuku`：`available, granted, API n, uid n (root|adb)`（或 `unavailable`）
  - `Screen`、`RAM`、`ExternalDir`（`raw=<getExternalFilesDir> (state=..., rootDir=...)`）、`Storage`（外置）、`Internal`（内部存储）、`Battery Opt`（`NOT ignored` = 未豁免电池优化）、`Schedule`（`alarmClock=<bool>, exactAlarm=<bool>`）、`SELinux`
- **`app_settings.txt`**：全部 App 设置 `key = value`；`mirrorChyanCdk`、`wakeCredential`、`yituliuOpenApiToken`、`penguinId`、`customBackgroundToken` 脱敏为 `<set>` / `<empty>`；`pendingChangelogContent` / `currentChangelogContent` / `liveUpdateCustomTrackerPath` 记在尾部 `omitted`。重点关注 `debugMode`、`virtualDisplayBackend`（`LEGACY`/`VDM`）、`closeAppOnTaskEnd`、`useHardwareScreenOff`、`wakeUnlockType`、`updateChannel`。
  - 尾部 `--- Lab Features ---` 段：实验室开关 `lab.<id> = true|false`（与 Sentry tag 同名）。只列当前机型适用的项，界面里置灰的不适用项不出现；整段缺失 = 本机无适用项，或导出版本早于实验室（`7d5da9c6`，`v0.30.0-beta.1` 及更早没有）。实验项以 `LabFeature.kt` 的 `LabFeatures.all` 为准；`lab.hyperos_dim_keep_alive`（小米）、`lab.magicos_skip_proximity_wnd`（荣耀 / 华为）的排障见 common-patterns 第 5、8 节。

### `gui/meow_log_*.log`（任务会话日志，App 侧）

- 归属：`MaaSessionLogger`，文件名 `meow_log_YYYYMMDD_HHmmss_N.log`（本地时间，N 为任务数），超 30 天启动时清理。
- 格式：JSON lines，`time` / `startTime` / `endTime` 为 epoch 毫秒；`content` 跟随界面语言（`zh`/`en`/`ko`），搜关键字时中英都要试。
- 只落盘、UI 不显示的 `TRACE` 行：
  - `[TaskParams] <type>: <json>` — 实际传给 `AsstAppendTask` 的参数
  - `[Telemetry] run_id=<id>` — 对应 Sentry 本轮 run id
- **footer `status`**（无 footer = App 进程被杀或崩溃未正常收尾，查 `error.log` 的 `Process exit [self]` 和 `crash_logs/`）：

  | status | 含义 |
  |---|---|
  | `COMPLETED` | `AllTasksCompleted` 收尾（单条任务链出错不影响它） |
  | `STOPPED` / `STOP_FAILED` | 用户、时长上限或看门狗停止 |
  | `SERVICE_DIED` | 运行中提权进程或 MaaCore worker 死亡；worker 死亡前面有 `MAA 核心推理进程异常终止` + `核心进程退出方式：<方式>`，提权进程断开是 `提权服务（Shizuku / Root）连接已断开，任务中止` |
  | `INIT_FAILED` / `DESTROYED` | MaaCore 回调 `InitFailed` / `Destroyed` |
  | `SERVICE_CONNECTING` / `BACKEND_UNAVAILABLE` / `BACKEND_NOT_GRANTED` / `RESOURCE_ERROR` / `ENVIRONMENT_UNSUPPORTED` / `PORTRAIT` / `INVALID_ASPECT_RATIO` / `REMOTE_ACCESS_UNAVAILABLE` | 前置检查拒绝启动（WARNING 级）；`ENVIRONMENT_UNSUPPORTED` = worker 文件 hook 装不上（退出码 91） |
  | `REMOTE_UNBOUND` | 启动途中服务被主动断开（关服务、切后端等），原失败步骤见同会话 `[Unbound]` 行（WARNING 级） |
  | `CREATE_INSTANCE_ERROR` / `SET_TOUCH_MODE_ERROR` / `DISPLAY_BACKEND_ERROR` / `DISPLAY_MODE_ERROR` / `VIRTUAL_DISPLAY_ERROR` / `VDM_DISPLAY_ERROR` / `MAA_CONNECT_ERROR` / `APPEND_ERROR` / `START_ERROR` / `REMOTE_CALL_STUCK` / `CORE_NOT_LOADED` | 启动链路中途失败（ERROR 级） |

### 日志环通用格式（`error_logs/`、`logcat/remote/`、`logcat/core/`）

- 三个进程都用 `libmeowlog`（`native/meowlog/meowlog.cpp`）钩住 liblog（Android 11+ 同时转发系统 logd，9/10 只写自有文件），进程内所有 `android.util.Log` / `__android_log_print` 都进文件，含框架类日志。
- 行格式：`[yyyy-MM-dd HH:mm:ss.SSS] [VERBOSE|DEBUG|INFO|WARN|ERROR|FATAL] [<buf> <pid>/<tid>] [<Tag>] msg`，本地时间。
- 级别：默认只记 `WARN+`；`debugMode` 开启后全级别，设置页切换对三个进程实时生效。**`INFO` 级关键行（`VD effective`、`display X asleep, wake ...`、`RemoteLabFlags`、`primary anti-dim`、`touch_disable_mode suppressed` 等）没开调试模式就不存在**，缺失不能当阴性证据。

### `error_logs/error.log`（App 侧）

- 归属：Timber（`AppLogTree`）→ `ApplicationLogWriter` → meowlog 路径模式；2 MB × 16 段（`error.log` 最新，`error.1.log`…`error.15.log` 号越大越旧）。Release 版类 Tag 会被 R8 混淆。
- 每次 App 启动写 `=== Application Start ===` 头（版本、设备、Android）；`debugMode` 下记回调 `onEvent: msg=...`（不含 `SubTaskStart`/`SubTaskCompleted`）。
- **`Process exit [self|game]`（API 30+，`ProcessExitRecorder` / `ProcessExitLog`）**：
  - 格式：`Process exit [self|game] <proc> pid=<n> at MM-dd HH:mm:ss.SSS reason=<NAME>(<id>) [detail=...] status=<s> importance=<NAME>(<n>) [pss=...] [rss=...] [desc="..."]`
  - 预期退出（升级/正常退出/任务自身 `forceStopPackage`）记 `INFO`，非预期记 `WARN`。
  - 强停调用方识别：`due to from pid N`（AOSP）、`due to from process:N`（MIUI）、`due to stop by N`（vivo OriginOS）——比对 `service_bind_debug.log` 的 `SERVICE_PID` 可判断是 MaaMeow 自己重启游戏还是外部强停。
  - 常见厂商查杀签名：`SIGNALED(2) status=9`（无 AMS 痕迹 `SIGKILL`，厂商守护进程杀，或虚拟屏销毁连带）、`LOW_MEMORY(3)`、`FREEZER(14)`、`AutoLockOffClean`（MIUI 锁屏清理）、`single-cleaner`（vivo 单划/后台清理）。
- worker 相关：
  - `MaaCore worker exited: {"pid","signaled","value","reason"[,"stderr"]} (expected=<bool>)`（当前 worker 退出就记，`expected=true` 为主动停止）与 `MaaCore worker died unexpectedly (pid=N, <方式>)`（仅非主动）。`reason` 只在被 SIGKILL 时非 0：1 = 请求退出后超时、2 = 卡在崩溃处理、3 = 心跳超时、4 = 宿主主动杀。`<方式>` 取值见 `WorkerExit.describe()`：`terminated by signal N (SIGSEGV)`、`killed: heartbeat timeout`、`killed: stuck in crash handler`、`exit code 90 (launch failed)` / `91 (hooks unsupported)` / `92 (MaaCore load failed)` / `127 (exec failed)` / `1 (uncaught exception)`。
  - `start MaaCore worker failed: <detail>`、`worker init failed, restarting worker and retrying once`、`elevated service died during worker init`、`LoadResource failed: <层路径>`、`MaaResourceLoader failed`、`bundled maa_base.pak unavailable`。
  - `output fds rejected, worker writes outputs locally`：外置输出 fd 被 SELinux 拒收（Android 16 已见），asst.log / crash.log 改写 worker 本地后由 App 按偏移拉取，本身不是故障。
  - `Recovered native crash log for CORE|REMOTE|APP pid=N (<bytes> bytes)`：进程异常死亡后从系统 logcat 补抓的崩溃栈已写入对应日志（CORE → `logcat/core/core.log`，REMOTE → `logcat/remote` 最新槽，APP → `error.log`）。
- 提权进程拉起：`Residual <proc> found before spawn`、`launcher exited early code=N`、`binder not attached within 15000ms`、`process died unexpectedly`。

### `service_bind_debug.log`（绑定链路，App 侧）

- 归属：`ServiceBootLogger`，512 KB 轮转到 `.1`，格式 `MM-dd HH:mm:ss.SSS  STAGE  msg`。
- 正常链路：`SESSION`（App 启动 pid）→ `BIND` → `CONNECTING` → `<SHIZUKU|ROOT>_SPAWN_CALL` → `<..>_PROCESS_CONNECTED` → `CB_ON_CONNECTED` → `BINDER_CONNECTED` → `SERVICE_PID pid=<n>`。
- 异常/诊断标记：
  - `BIND_DENIED`（未授权）、`BIND_REFUSED`、`BIND_SKIP`、`<..>_PROCESS_FAIL`、`CB_ON_ERROR`、`CB_ON_CONNECTED_DEAD` / `CB_ON_CONNECTED_STALE`、`CONNECT_TIMEOUT`、`GET_INSTANCE_TIMEOUT`
  - `<..>_RESIDUAL_FOUND` / `RESIDUAL_EXITED` / `RESIDUAL_KILLED`（启动前清理残留提权进程）
  - `CALL_STUCK call=<name> after <ms>ms`（远程调用卡死触发自动重启）
  - `CB_ON_DISCONNECTED` / `BINDER_DIED` / `BINDER_DIED_STALE` / `STATE_DIED` / `STATE_DISCONNECTED`

### `remote/`（导出时经提权服务补进，App 侧不可见的文件）

- `remote/{shizuku,root}_launch_debug.log`：`liblauncher.so` 写在 `/data/local/tmp/maameow_runtime*/`，每次拉起覆盖；记录 apk 路径、mount namespace、shell uid 降权、`execv app_process`、`BootstrapClient` 回投 binder 及 `[MC] WARN:` 早期告警。提权服务不在线时 App 兜底读当前后端那份；拉起失败时 App 会把全文抄进 `error.log`。
- `remote/remote.N.log` / `remote/core.N.log`：日志环 fd 被拒收时提权进程 / worker 改写本地运行目录的尾部 64 KB；正常情况不存在。
- `remote/avc_denied.log`：导出时 App 与提权进程相关的 `avc: denied` 快照，查 SELinux 拦截。
- 导出时提权服务未连接，除兜底 launch log 外整个 `remote/` 缺失。

### `logcat/remote/remote.N.log`（提权进程）

- 8 槽 × 4 MB，槽号不代表新旧，按修改时间排序；App 在握手时打开外置文件 fd 交给提权进程追加写。
- tag：`Ln` 恒为 `MaaMeow`（消息前缀即类名，如 `RemoteService:`、`PowerController:`、`WakeUnlock:`）；native 为 `LibBridge`、`WorkerHost`、`DebugWatcher`。
- 启动阶段：`[BOOT] <epochMs> CTOR_START → CTOR_DONE → SETUP_BEGIN → SETUP_XMSF_RESTORED → SETUP_DONE`（INFO 级，需 `debugMode`）。
- 内容：虚拟屏（`VD created` / `VD effective: group=..., flags=...`、`VdmDisplayController`）、`PowerController`、`StaleFrameGuard`、`GameFpsMonitor`、`WakeUnlock`、拉起游戏与首帧等待、worker 看门狗（`WorkerHost: worker N heartbeat timeout|stuck in crash handler|ctrl broken while alive, killing`、`WorkerHost start failed`）、Fatal signal。

### `logcat/core/core.N.log` & `logcat/core/core.log`（MaaCore worker）

- `core.N.log`：8 槽 × 4 MB，同上按修改时间排序。tag `MaaWorkerMain`（启动 `main.c`）、`MaaWorker`、`MaaWorkerVfs`（`/maa_vfs` 文件 hook）。关键行：`InstallHooks: ...`、`load MaaCore: ...`、`MountLayers: ...`、`AppendTask mounts: ...`、`AttachShm: ...`（帧共享内存）、`attach core log ring failed`、`lifeline closed, exiting`（提权进程先死）、`ctrl ..., exiting`。
- `core.log`：worker 意外死亡后 App 经提权服务从系统 logcat 补抓的崩溃栈（`CrashLogRecovery`），native crash 优先看这里。
- MaaCore 业务日志不在这里，在 `asst.log`。

### `asst.log` / `asst.bak.log` & `interface/*.png` & `maacore_crash.log`（MaaCore 输出）

- **`asst.log`**：MaaCore 写外置 `Maa/.out/asst.{0,1}.log` 两槽（`asst.ctl` 记当前槽与代际），App 镜像成 `asst.log` / `asst.bak.log`。格式 `[yyyy-MM-dd HH:mm:ss.SSS][LVL][Px<pid>][Tx<tid>]`，`Px` 是 **worker pid**（不是 `SERVICE_PID`）。分析 MaaCore 内部状态机、OCR/模板匹配、截屏耗时、`start_game` 耗时与资源加载失败的最权威依据。
- **`interface/*.png`** 等调试产物：worker 写在本地 userdir，App 按变更提示对账拉回（worker 本地上限 200 MB / 3000 个文件）。任务链失败时的缓存帧截图，直接看图判断卡在哪个界面或是否纯黑（例如 1280×720 仅数 KB 通常是纯黑帧）。
- **`maacore_crash.log`**：MaaCore 的 `crash.log`（在 `Maa/` 根）改名入包，避免和 `debug/crash.log` 重名。
- **`crash_logs/`**（App 侧）：`crash_*.txt`（最多 10 个）= Java 未捕获异常；`anr_<ts>_pid<pid>.txt` = 系统记录的 App ANR 线程栈。
- **`properties.txt`**：`getprop` 全量输出，看 ROM（如 `ro.vivo.os.build.display.id`、`ro.miui.*`）、SurfaceFlinger/display 属性。

---

## 高价值搜索信号速查

- **`meow_log`**：
  - `MAA 核心推理进程异常终止` + `核心进程退出方式：…`（worker 死）/ `提权服务（Shizuku / Root）连接已断开，任务中止`（提权进程断）/ `MAA服务异常终止`
  - `无法连接远程服务` / `远程服务无响应，已自动重启服务`（`REMOTE_CALL_STUCK`）
  - `当前系统环境不支持运行 MaaCore（文件 hook 初始化失败）`（`ENVIRONMENT_UNSUPPORTED`）
  - `VDM 独立虚拟屏创建失败`（`VDM_DISPLAY_ERROR`） / `虚拟屏模式已更改，但上一轮的虚拟屏还在`（`DISPLAY_BACKEND_ERROR`） / `启动虚拟显示失败`（`VIRTUAL_DISPLAY_ERROR`）
  - `当前系统缺少后台虚拟屏所需权限，已改用兼容方式创建`（Legacy 降级 `vd.tier > 0`，落回 `group 0`）
  - `启动 MaaCore 超时或失败`（`AsyncConnect` 超时，时长见 common-patterns 第 7 节） / `任务加入队列失败` / `没有任务成功加入队列`（`APPEND_ERROR`）
  - `游戏进程未启动或被异常关闭` + 紧跟的 `退出原因（时间）：… [reason, …]`
  - `游戏窗口已离开虚拟显示器且自动拉回失败` / `游戏画面帧率`（`<30` 或 `<50` FPS）
  - `系统拒绝了前台服务权限(FOREGROUND_SERVICE_SPECIAL_USE)` / `已达到运行时长上限`（非故障）
- **`asst.log`**：
  - `[ERR]` / `[WRN]`、`Templ file exists in multiple paths`、`get stage info failed`、`operator name recognition failed`、`Unknown facility`、`Login failed, entering game-restart loop`
  - `start_game | leave, 5xxx ms`（≥5000 ms 强烈指向拉起游戏后 5s 等不到新帧，虚拟屏休眠/无帧输出；对应 `logcat/remote` 的 `RemoteService: no new frame within 5000ms after start`）
- **`error.log`**：`MaaCore worker exited` / `died unexpectedly`、`start MaaCore worker failed`、`LoadResource failed`、`Recovered native crash log`、`Process exit [self|game]`
- **`logcat/remote`**（WARN 级默认就有，其余需 `debugMode`）：
  - WARN：`VD requested OWN_DISPLAY_GROUP but landed in group 0`、`RemoteService: display <id> asleep, recreating`、`RemoteService: no new frame within 5000ms after start`、`StaleFrameGuard: nothing draws display ... frame buffer blanked`、`WorkerHost: worker N heartbeat timeout|stuck in crash handler`、`DeadObjectException`
  - INFO：`VD effective: group=...`、`PowerController: display <id> asleep, wake ok|failed`、`RemoteLabFlags: active=<ids>|none`（提权侧实际生效的实验项，每次连接与变更都打）、`PowerController: primary anti-dim active|paused for displayId=<id>`、`touch_disable_mode suppressed|restored ...`（解锁流程前缀 `WakeUnlock:`，手势录制前缀 `TouchDisableModeGuard:`；`skip` / `failed` 为 WARN）
- **`logcat/core`**：`InstallHooks:`、`load MaaCore:`、`MountLayers:`、`AttachShm:`、`lifeline closed, exiting`、`core.log` 里的 `Fatal signal` / `SIGSEGV` / `SIGABRT` 栈
