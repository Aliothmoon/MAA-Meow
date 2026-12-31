package com.aliothmoon.maameow.domain.models

import com.aliothmoon.maameow.constant.OFFICIAL_SHIZUKU_PACKAGE
import com.aliothmoon.maameow.constant.VirtualDisplayBackendMode
import com.aliothmoon.preferences.PrefKey
import com.aliothmoon.preferences.PrefSchema
import kotlinx.serialization.Serializable

enum class VirtualDisplayBackend(val remoteMode: Int) {
    AUTO(VirtualDisplayBackendMode.AUTO),
    LEGACY(VirtualDisplayBackendMode.LEGACY),
    VDM(VirtualDisplayBackendMode.VDM),
}

@Serializable
@PrefSchema
data class AppSettings(
    @PrefKey(default = "ACCESSIBILITY")
    val overlayMode: String = "ACCESSIBILITY",

    @PrefKey(default = "BACKGROUND")
    val runMode: String = "BACKGROUND",

    @PrefKey(default = "GITHUB")
    val updateSource: String = "GITHUB",

    @PrefKey(default = "")
    val mirrorChyanCdk: String = "",

    /** GitHub 反代加速域名（gh-proxy 类），空表示不启用；纯域名自动补 https://，仅支持 HTTPS */
    @PrefKey(default = "")
    val githubProxy: String = "",

    /** Mirror酱 CDK 到期时间（Unix 秒），0 未知，1 已过期但时间未知 */
    @PrefKey(default = "0")
    val mirrorChyanCdkExpiresAt: String = "0",

    @PrefKey(default = "false")
    val debugMode: String = "false",

    @PrefKey(default = "true")
    val autoCheckUpdate: String = "true",

    /** 自动下载更新策略，取值见 [AutoDownloadPolicy]，兼容旧版布尔值 */
    @PrefKey(default = "OFF")
    val autoDownloadUpdate: String = "OFF",

    @PrefKey(default = "SHIZUKU")
    val startupBackend: String = "SHIZUKU",

    @PrefKey(default = "false")
    val skipShizukuCheck: String = "false",

    /**
     * Shizuku 管理器快捷入口是否启用。
     * 入口包名默认官方 Shizuku，可由用户选择自定义应用。
     */
    @PrefKey(default = "false")
    val shizukuShortcutEnabled: String = "false",

    @PrefKey(default = OFFICIAL_SHIZUKU_PACKAGE)
    val shizukuLaunchPackage: String = OFFICIAL_SHIZUKU_PACKAGE,

    @PrefKey(default = "false")
    val muteOnGameLaunch: String = "false",

    /** 非空表示该包可能残留 MaaMeow 设置的静音，需要在关闭或重连时恢复。 */
    @PrefKey(default = "")
    val mutedGamePackage: String = "",

    @PrefKey(default = "false")
    val skipColorOsPermissionMonitorWarning: String = "false",

    /** 自定义游戏包名，客户端 → 包名的 JSON，空即全用默认 */
    @PrefKey(default = "")
    val gamePackages: String = "",

    @PrefKey(default = "false")
    val closeAppOnTaskEnd: String = "false",

    /** [ShutdownOnTaskEnd] 名；实验项关着时不生效 */
    @PrefKey(default = "OFF")
    val shutdownOnTaskEnd: String = "OFF",

    /** 主任务链运行时长上限，到点停止并视为自动结束 */
    @PrefKey(default = "false")
    val runDurationLimitEnabled: String = "false",

    @PrefKey(default = "240")
    val runDurationLimitMinutes: String = "240",

    @PrefKey(default = "false")
    val useHardwareScreenOff: String = "false",

    @PrefKey(default = "STABLE")
    val updateChannel: String = "STABLE",

    @PrefKey(default = "false")
    val showTouchPreview: String = "false",

    @PrefKey(default = "SYSTEM")
    val themeMode: String = "SYSTEM",

    @PrefKey(default = "DEFAULT")
    val eventNotificationLevel: String = "DEFAULT",

    /** 旧版「超级岛兼容模式」，只读：关过的老用户自动档跳过超级岛 */
    @PrefKey(default = "true")
    val liveIslandXmsfBypass: String = "true",

    /** 实况展示方式：空为自动，否则为 LiveBackend 名 */
    @PrefKey(default = "")
    val liveBackend: String = "",

    /** 实况短文本内容，取值见 LiveUpdateChipContent */
    @PrefKey(default = "BOTH")
    val liveUpdateChipContent: String = "BOTH",

    /** 实况进度条配色，取值见 LiveUpdateColorScheme */
    @PrefKey(default = "DEFAULT")
    val liveUpdateColorScheme: String = "DEFAULT",

    /** 自定义主色 HEX，仅 CUSTOM 配色生效 */
    @PrefKey(default = "")
    val liveUpdateCustomColor: String = "",

    /** 实况图标，取值见 LiveUpdateTrackerIcon */
    @PrefKey(default = "DEFAULT")
    val liveUpdateTrackerIcon: String = "DEFAULT",

    /** 自定义图标文件路径，仅 CUSTOM 图标生效 */
    @PrefKey(default = "")
    val liveUpdateCustomTrackerPath: String = "",

    @PrefKey(default = "P720")
    val backgroundResolution: String = "P720",

    /** 后台虚拟屏创建方式，14+ 展示 */
    @PrefKey(default = "AUTO")
    val virtualDisplayBackend: String = "AUTO",

    @PrefKey(default = "SYSTEM")
    val language: String = "SYSTEM",

    /** 最近检查到的新版本更新说明，同 WPF VersionUpdate.body，不清空 */
    @PrefKey(default = "")
    val pendingChangelogVersion: String = "",

    @PrefKey(default = "")
    val pendingChangelogContent: String = "",

    /** 已弹过首启公告的版本；旧版本弹完会清空 pending，日志只剩这份 */
    @PrefKey(default = "")
    val currentChangelogVersion: String = "",

    @PrefKey(default = "")
    val currentChangelogContent: String = "",

    /** 划火柴模式（Core DeploymentWithPause）；与 WPF RuntimeSettings.DeployWithPause 同名同默认 */
    @PrefKey(default = "false")
    val deployWithPause: String = "false",

    @PrefKey(name = "announcement_read_version", default = "")
    val announcementReadHash: String = "",

    /** 已看过的首启引导版本，小于当前版本则展示 */
    @PrefKey(default = "0")
    val onboardingSeenVersion: String = "0",

    /** 首启强制引导自动弹出过几次，没走完再弹时放开跳过 */
    @PrefKey(default = "0")
    val onboardingAutoStarts: String = "0",

    @PrefKey(default = "false")
    val forceFullscreenOnVirtualDisplay: String = "false",

    /**
     * 后台模式任务运行中，回桌面时是否自动进入系统画中画
     * 会改变按 Home 的默认行为，故可关
     */
    @PrefKey(default = "true")
    val pipOnHome: String = "true",

    /**
     * 是否启用 Android 特化任务覆盖（overrides/resource/tasks/tasks.json）
     * 启用后该目录作为最高优先级覆盖层，在加载链末位加载
     */
    @PrefKey(default = "false")
    val tasksOverrideEnabled: String = "false",

    /** 旧版「系统莫奈主题色」开关，只读：themeColorSource 为空时据此推导 */
    @PrefKey(default = "false")
    val useSystemMonetColor: String = "false",

    @PrefKey(default = "")
    val themeColorSource: String = "",

    /** 自定义主题种子色 #RRGGBB */
    @PrefKey(default = "#2B6BCA")
    val themeSeedColor: String = "#2B6BCA",

    /**
     * 页面缩放。
     * - `auto` / `0`：按最小宽度自动推荐（新装默认）
     * - `80`~`110`：手动百分比（已有用户存的值保持不动）
     */
    @PrefKey(default = "auto")
    val fontSizeScale: String = "auto",

    /** 是否显示成就解锁时的 Snackbar 提示 */
    @PrefKey(default = "true")
    val showAchievementSnackbar: String = "true",

    /** 是否启用主界面自定义图片背景（仅四个主 Tab 生效） */
    @PrefKey(default = "false")
    val customBackgroundEnabled: String = "false",

    /**
     * 图片文件固定存放在 filesDir/backgrounds/bg.jpg，路径本身无需持久化。
     */
    @PrefKey(default = "")
    val customBackgroundToken: String = "",

    /** 背景图不透明度 0~100（默认 80） */
    @PrefKey(default = "80")
    val customBackgroundImageAlpha: String = "80",

    /** 背景遮罩强度 0~100（默认 25，用于保证前景文字可读性） */
    @PrefKey(default = "25")
    val customBackgroundScrim: String = "25",

    /** 背景模糊强度 0~100（默认 0，仅 API 31+ 生效） */
    @PrefKey(default = "0")
    val customBackgroundBlur: String = "0",

    /** 是否用背景图做原生莫奈取色（生成的配色覆盖主题） */
    @PrefKey(default = "false")
    val customBackgroundMonet: String = "false",

    // ───────────────── 定时唤醒 + 解锁 ─────────────────

    /** 解锁方式：swipe / pin，默认滑动（无密码） */
    @PrefKey(default = "swipe")
    val wakeUnlockType: String = "swipe",

    /** 解锁 PIN（纯数字）；仅 type=pin 时使用 */
    @PrefKey(default = "")
    val wakeCredential: String = "",

    /** 定时黑名单，包名逗号分隔 */
    @PrefKey(default = "")
    val scheduleAppBlacklist: String = "",

    @PrefKey(default = "true")
    val reportToPenguin: String = "true",

    @PrefKey(default = "true")
    val reportToYituliu: String = "true",

    /** 企鹅物流 ID；一图流 uuid 共用 */
    @PrefKey(default = "")
    val penguinId: String = "",

    /** 一图流 OpenAPI Token，只用于干员识别拉取 */
    @PrefKey(default = "")
    val yituliuOpenApiToken: String = "",

    /** 按配置分别设置一图流 Token，见 YituliuTokenRepository */
    @PrefKey(default = "false")
    val yituliuTokenPerProfile: String = "false",

    /** 干员识别从一图流拉取，不再进游戏截图识别 */
    @PrefKey(default = "false")
    val operBoxUseYituliuApi: String = "false",

    /** 自动战斗用一图流练度辅助编队，自动战斗页与设置页共用 */
    @PrefKey(default = "false")
    val operBoxAssistEnabled: String = "false",

    /** 作业搜索干员匹配，有干员数据才生效 */
    @PrefKey(default = "true")
    val copilotOperMatchEnabled: String = "true",

    /** OperatorMatchMode 名，逗号分隔 */
    @PrefKey(default = "READY,BORROW,TRAIN")
    val copilotOperMatchModes: String = "READY,BORROW,TRAIN",

    /** 牛杂活动商店黑名单：勾选的常用商品物品 id，逗号分隔 */
    @PrefKey(default = "")
    val eventShopBlacklistPresets: String = "",

    /** 牛杂活动商店黑名单：自定义商品关键词，分号分隔 */
    @PrefKey(default = "")
    val eventShopBlacklistCustom: String = "",

    /** 牛杂黄票商店兑换寻访凭证 */
    @PrefKey(default = "true")
    val yellowTicketHeadhuntingPermit: String = "true",

    /** 牛杂黄票商店兑换模组数据块 */
    @PrefKey(default = "false")
    val yellowTicketModuleDataBlock: String = "false",

    /** 牛杂生息演算设置 JSON；空串表示从未保存，可接收旧任务链迁入 */
    @PrefKey(default = "")
    val reclamationConfig: String = "",

    /** 牛杂卫戍协议设置 JSON；空串表示从未保存 */
    @PrefKey(default = "")
    val strongholdProtocolConfig: String = "",

    /** 帮助改进本项目：匿名上报崩溃、任务统计与失败现场 */
    @PrefKey(default = "true")
    val telemetryEnabled: String = "true",

    /** 喝醉过但还没醒酒，下次启动提示 */
    @PrefKey(default = "false")
    val pallasHangover: String = "false",

    )
