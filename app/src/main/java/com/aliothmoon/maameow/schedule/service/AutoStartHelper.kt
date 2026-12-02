package com.aliothmoon.maameow.schedule.service

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.edit
import com.aliothmoon.maameow.utils.device.Manufacturer

/**
 * 国产 ROM 自启动设置页面引导
 *
 * 各厂商有私有的后台自启动管理，无标准 API，只能尝试打开对应的设置 Activity
 *
 * 决策在 [AutoStartResolution]，本类只做 Intent 解析与 prefs 记录
 * 厂商包可见性依赖 manifest 的 <queries> 声明
 */
object AutoStartHelper {

    /** [id] 须唯一：同厂商多个候选页要分开取 id，[intentFor] 按 id 取回 */
    data class OemEntry(val id: String, val intent: Intent)

    private val AUTOSTART_INTENTS = listOf(
        // Xiaomi MIUI / HyperOS
        OemEntry(
            "xiaomi",
            Intent().setComponent(
                ComponentName(
                    "com.miui.securitycenter",
                    "com.miui.permcenter.autostart.AutoStartManagementActivity"
                )
            ),
        ),
        // OPPO ColorOS
        OemEntry(
            "coloros",
            Intent().setComponent(
                ComponentName(
                    "com.coloros.safecenter",
                    "com.coloros.safecenter.startupapp.StartupAppListActivity"
                )
            ),
        ),
        // OPPO 旧版
        OemEntry(
            "oppo",
            Intent().setComponent(
                ComponentName(
                    "com.oppo.safe",
                    "com.oppo.safe.permission.startup.StartupAppListActivity"
                )
            ),
        ),
        // OnePlus 并入 ColorOS 前
        OemEntry(
            "oneplus",
            Intent().setComponent(
                ComponentName(
                    "com.oneplus.security",
                    "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"
                )
            ),
        ),
        // Vivo OriginOS / FuntouchOS
        OemEntry(
            "vivo",
            Intent().setComponent(
                ComponentName(
                    "com.vivo.permissionmanager",
                    "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"
                )
            ),
        ),
        // Vivo 旧版 i管家
        OemEntry(
            "vivo_iqoo",
            Intent().setComponent(
                ComponentName(
                    "com.iqoo.secure",
                    "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"
                )
            ),
        ),
        // Huawei EMUI / HarmonyOS
        OemEntry(
            "huawei",
            Intent().setComponent(
                ComponentName(
                    "com.huawei.systemmanager",
                    "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
                )
            ),
        ),
        // Huawei 旧版 EMUI
        OemEntry(
            "huawei_appcontrol",
            Intent().setComponent(
                ComponentName(
                    "com.huawei.systemmanager",
                    "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity"
                )
            ),
        ),
        OemEntry(
            "huawei_protect",
            Intent().setComponent(
                ComponentName(
                    "com.huawei.systemmanager",
                    "com.huawei.systemmanager.optimize.process.ProtectActivity"
                )
            ),
        ),
        // Honor（独立后）
        OemEntry(
            "honor",
            Intent().setComponent(
                ComponentName(
                    "com.hihonor.systemmanager",
                    "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"
                )
            ),
        ),
        // Samsung
        OemEntry(
            "samsung_cn_autorun",
            Intent().setComponent(
                ComponentName(
                    "com.samsung.android.sm_cn",
                    "com.samsung.android.sm.ui.ram.AutoRunActivity"
                )
            ),
        ),
        OemEntry(
            "samsung_cn",
            Intent().setComponent(
                ComponentName(
                    "com.samsung.android.sm_cn",
                    "com.samsung.android.sm.ui.battery.BatteryActivity"
                )
            ),
        ),
        OemEntry(
            "samsung",
            Intent().setComponent(
                ComponentName(
                    "com.samsung.android.lool",
                    "com.samsung.android.lool.activity.applist.AppListActivity"
                )
            ),
        ),
        // Lenovo
        OemEntry(
            "lenovo_autorun",
            Intent().setComponent(
                ComponentName(
                    "com.zui.safecenter",
                    "com.lenovo.safecenter.MainTab.LeSafeMainActivity"
                )
            ),
        ),
        OemEntry(
            "lenovo_clean",
            Intent().setComponent(
                ComponentName(
                    "com.zui.safecenter",
                    "com.zui.safecenter.clean.CleanActivity"
                )
            ),
        ),
        // Meizu Flyme
        OemEntry(
            "meizu",
            Intent().setComponent(
                ComponentName(
                    "com.meizu.safe",
                    "com.meizu.safe.permission.SmartBGActivity"
                )
            ),
        ),
        OemEntry(
            "meizu_appsec",
            Intent("com.meizu.safe.security.SHOW_APPSEC").setPackage("com.meizu.safe"),
        ),
        // ZTE
        OemEntry(
            "zte",
            Intent().setComponent(
                ComponentName(
                    "com.zte.heartyservice",
                    "com.zte.heartyservice.autostart.HeartifyAutoStartActivity"
                )
            ),
        ),
        OemEntry(
            "zte_autorun",
            Intent().setComponent(
                ComponentName(
                    "com.zte.heartyservice",
                    "com.zte.heartyservice.autorun.AppAutoRunManager"
                )
            ),
        ),
    )

    /** 命中即停：一台设备只会属于一家厂商，全扫要白做多次跨进程 resolveActivity */
    fun resolvableOemIds(context: Context): List<String> = listOfNotNull(
        AUTOSTART_INTENTS.firstOrNull { canLaunch(context, it.intent) }?.id
    )

    /** 解析得到不代表打得开：未导出或要权限的页面 startActivity 会抛 SecurityException */
    private fun canLaunch(context: Context, intent: Intent): Boolean {
        val info = context.packageManager.resolveActivity(intent, 0)?.activityInfo ?: return false
        if (!info.exported) return false
        val permission = info.permission ?: return true
        return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }

    /** 厂商页打不开就退到应用详情页，总得给用户一个能落脚的地方 */
    fun launch(context: Context, target: AutoStartTarget): Boolean {
        val primary = intentFor(context, target)
        if (primary != null && runCatching { context.startActivity(primary) }.isSuccess) return true
        if (target == AutoStartTarget.AppDetails) return false
        return runCatching { context.startActivity(appDetailsIntent(context)) }.isSuccess
    }

    /** null = 无需引导 */
    fun resolveTarget(context: Context): AutoStartTarget? =
        AutoStartResolution.select(resolvableOemIds(context), Manufacturer.isKnownRestrictive())

    private fun intentFor(context: Context, target: AutoStartTarget): Intent? = when (target) {
        is AutoStartTarget.Oem -> AUTOSTART_INTENTS.firstOrNull { it.id == target.id }?.intent?.let { base ->
            Intent(base).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (target.id == "meizu_appsec") {
                    putExtra("packageName", context.packageName)
                }
            }
        }
        AutoStartTarget.AppDetails -> appDetailsIntent(context)
    }

    fun appDetailsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    // ===== 每启动周期最多提醒一次，用户可永久关闭 =====

    private const val PREFS_REMINDED_BOOT_TOKEN = "autostart_reminded_boot_token"
    private const val PREFS_REMINDED_UPTIME = "autostart_reminded_uptime"
    private const val PREFS_NEVER_REMIND = "autostart_never_remind"

    /** 旧版一次性标记，仅用于迁移 */
    private const val PREFS_LEGACY_GUIDED = "autostart_guided"

    /** 读不到（异常 ROM）返回 null，调用方回退 uptime 语义 */
    fun currentBootToken(context: Context): String? = runCatching {
        val count = Settings.Global.getLong(
            context.contentResolver,
            Settings.Global.BOOT_COUNT,
            -1L,
        )
        if (count >= 0) count.toString() else null
    }.getOrNull()

    /** 不迁移的话，老用户升级后会重新挨弹窗 */
    private fun migrateLegacyGuidedFlag(prefs: SharedPreferences) {
        if (!prefs.contains(PREFS_LEGACY_GUIDED)) return
        val guided = prefs.getBoolean(PREFS_LEGACY_GUIDED, false)
        prefs.edit {
            remove(PREFS_LEGACY_GUIDED)
            if (guided) putBoolean(PREFS_NEVER_REMIND, true)
        }
    }

    /** 本启动周期是否应当提醒 */
    fun shouldRemindThisBoot(context: Context, prefs: SharedPreferences): Boolean {
        migrateLegacyGuidedFlag(prefs)
        return AutoStartResolution.shouldRemind(
            neverRemind = prefs.getBoolean(PREFS_NEVER_REMIND, false),
            currentBootToken = currentBootToken(context),
            lastRemindedBootToken = prefs.getString(PREFS_REMINDED_BOOT_TOKEN, null),
            currentUptimeMs = SystemClock.elapsedRealtime(),
            lastRemindedUptimeMs = prefs.getLong(PREFS_REMINDED_UPTIME, -1L).takeIf { it >= 0 },
        )
    }

    fun markRemindedThisBoot(context: Context, prefs: SharedPreferences) {
        val token = currentBootToken(context)
        prefs.edit {
            if (token != null) {
                putString(PREFS_REMINDED_BOOT_TOKEN, token)
            } else {
                putLong(PREFS_REMINDED_UPTIME, SystemClock.elapsedRealtime())
            }
        }
    }

    fun markNeverRemind(prefs: SharedPreferences) {
        prefs.edit { putBoolean(PREFS_NEVER_REMIND, true) }
    }
}
