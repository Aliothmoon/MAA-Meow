package com.aliothmoon.maameow.data.model

import com.aliothmoon.maameow.data.resource.ServerTimezone
import com.aliothmoon.maameow.maa.task.MaaTaskParams
import com.aliothmoon.maameow.maa.task.MaaTaskType
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.LocalDate

/**
 * 获取信用及购物配置
 *
 * 完整迁移自 WPF MallSettingsUserControlModel.cs 和 AsstMallTask.cs
 * 包含访问好友、信用购物、借助战等全部配置项
 *
 * WPF 源文件:
 * - ViewModel: MallSettingsUserControlModel.cs
 * - Model: AsstMallTask.cs
 * - View: MallSettingsUserControl.xaml
 *
 * MaaCore JSON 参数映射:
 * - credit_fight: 借助战
 * - formation_index: 编队索引
 * - visit_friends: 访问好友
 * - shopping: 购物
 * - buy_first: 优先购买列表
 * - blacklist: 黑名单列表
 * - force_shopping_if_credit_full: 溢出时无视黑名单
 * - only_buy_discount: 只买打折物品
 * - reserve_max_credit: 预留300信用
 */
@Serializable
data class MallConfig(
    // ============ 访问好友 ============

    /**
     * 访问好友获取信用点
     * 对应 WPF: CreditVisitFriendsEnabled
     * MaaCore JSON: visit_friends
     */
    val visitFriends: Boolean = true,

    /** 与 WPF 一致默认关闭，按服务器凌晨 4 点换日 */
    val visitFriendsOnceADay: Boolean = false,
    val visitFriendsLastDate: String = "",

    // ============ 借助战 ============

    /**
     * 借助战打 OF-1 获取额外信用点
     * 对应 WPF: CreditFightTaskEnabled
     * MaaCore JSON: credit_fight
     */
    val creditFight: Boolean = false,

    /** 与 WPF 一致，按服务器凌晨 4 点换日，仅在成功后记录 */
    val creditFightOnceADay: Boolean = true,
    val creditFightLastDate: String = "",

    /**
     * 借助战编队选择
     * 对应 WPF: CreditFightSelectFormation
     * MaaCore JSON: formation_index
     *
     * 选项:
     * - 0: 当前编队
     * - 1-4: 编队1-4
     */
    val creditFightFormation: Int = 0,

    // ============ 信用购物 ============

    /**
     * 购买信用商店物品
     * 对应 WPF: CreditShopping
     * MaaCore JSON: shopping
     */
    val shopping: Boolean = true,

    /**
     * 优先购买列表
     * 对应 WPF: CreditFirstList
     * MaaCore JSON: buy_first
     *
     * 默认值参考 WPF LocalizationHelper.GetString("HighPriorityDefault")
     */
    val buyFirst: List<String> = listOf("招聘许可", "龙门币"),

    /**
     * 黑名单列表（不购买的物品）
     * 对应 WPF: CreditBlackList
     * MaaCore JSON: blacklist
     *
     * 默认值参考 LocalizationHelper.GetString("BlacklistDefault")
     * 注意: 为与 WPF 对齐，序列化时会按客户端并入固定黑名单角色
     */
    val blacklist: List<String> = listOf("碳", "家具零件", "加急许可"),

    /**
     * 溢出时无视黑名单
     * 对应 WPF: CreditForceShoppingIfCreditFull
     * MaaCore JSON: force_shopping_if_credit_full
     *
     * 启用后，信用点即将溢出时会购买黑名单物品
     */
    val forceShoppingIfCreditFull: Boolean = false,

    /**
     * 只买打折物品
     * 对应 WPF: CreditOnlyBuyDiscount
     * MaaCore JSON: only_buy_discount
     *
     * 注意: 未打折的优先购买列表物品仍会购买
     */
    val onlyBuyDiscount: Boolean = false,

    /**
     * 预留300信用点
     * 对应 WPF: CreditReserveMaxCredit
     * MaaCore JSON: reserve_max_credit
     *
     * 启用后，信用点低于300时停止购买
     */
    val reserveMaxCredit: Boolean = false
) : TaskParamProvider {
    companion object {
        /**
         * 编队选项，0 为当前编队
         * 对应 WPF: FormationSelectList
         */
        val FORMATION_OPTIONS = listOf(0, 1, 2, 3, 4)

        private val FIXED_BLACKLIST_BY_CLIENT = mapOf(
            "Official" to listOf("讯使", "嘉维尔", "坚雷"),
            "Bilibili" to listOf("讯使", "嘉维尔", "坚雷"),
            "YoStarEN" to listOf("Courier", "Gavial", "Dur-nar"),
            "YoStarJP" to listOf("クーリエ", "ガヴィル", "ジュナー"),
            "YoStarKR" to listOf("쿠리어", "가비알", "듀나"),
            "txwy" to listOf("訊使", "嘉維爾", "堅雷")
        )
        private val FIXED_OPERATORS = FIXED_BLACKLIST_BY_CLIENT.values.flatten().toSet()
        private val DEFAULT_CATALOG = MallCatalog()
    }

    override fun migrate(): MallConfig = normalized(DEFAULT_CATALOG)

    // 没有唤醒节点时，服务器取决于运行时会话。读档只处理别名和同名重复项。
    internal fun migrateForClient(clientType: String?): MallConfig = when {
        clientType == null || clientType !in WakeUpConfig.CLIENT_TYPES -> canonicalized(DEFAULT_CATALOG)
        clientType == "Official" || clientType == "Bilibili" -> migrate()
        else -> normalized(MallCatalog(clientType))
    }

    private fun canonicalized(catalog: MallCatalog): MallConfig {
        val requested = catalog.keys(buyFirst).filterNot { it in FIXED_OPERATORS }
        val blocked = catalog.keys(blacklist).filterNot { it in requested }
        return if (requested == buyFirst && blocked == blacklist) this
        else copy(buyFirst = requested, blacklist = blocked)
    }

    internal fun normalized(catalog: MallCatalog): MallConfig {
        val current = canonicalized(catalog)
        // 不同关键词命中同一商品时保留黑名单，避免删掉「碳」后普通购买也会买碳。
        val first = current.buyFirst.filterNot { key -> current.blacklist.any { catalog.overlaps(key, it) } }
        return if (first == current.buyFirst) current else current.copy(buyFirst = first)
    }

    override fun toTaskParams(ctx: TaskParamContext): List<MaaTaskParams> {
        val items = ctx.itemHelper.itemsFor(ctx.clientType)
        val catalog = MallCatalog(ctx.clientType) { items[it]?.name }
        val current = normalized(catalog)
        val priority = current.buyFirst.map(catalog::nameOf)
        val mergedBlacklist = current.blacklist.map(catalog::nameOf) + FIXED_BLACKLIST_BY_CLIENT[ctx.clientType].orEmpty()
        val today = ServerTimezone.getYjDate(ctx.clientType)
        // 本任务自身开启，且整条链的前提也成立时才借助战
        val creditFightEnabled = isCreditFightAvailable(today) &&
                ctx.chainAllowsCreditFight
        val paramsJson = buildJsonObject {
            // 访问好友
            put("visit_friends", isVisitFriendsAvailable(today))

            // 借助战
            put("credit_fight", creditFightEnabled)
            if (creditFightEnabled) {
                put("formation_index", creditFightFormation)
            }

            // 购物
            put("shopping", shopping)
            if (priority.isNotEmpty()) {
                put("buy_first", JsonArray(priority.map { JsonPrimitive(it) }))
            }
            if (mergedBlacklist.isNotEmpty()) {
                put("blacklist", JsonArray(mergedBlacklist.distinct().map { JsonPrimitive(it) }))
            }

            // 高级选项
            put("force_shopping_if_credit_full", forceShoppingIfCreditFull)
            put("only_buy_discount", onlyBuyDiscount)
            put("reserve_max_credit", reserveMaxCredit)
        }
        return listOf(MaaTaskParams(MaaTaskType.MALL, paramsJson.toString()))
    }

    fun isCreditFightAvailable(today: LocalDate): Boolean =
        onceADayAllows(creditFight, creditFightOnceADay, creditFightLastDate, today)

    fun isVisitFriendsAvailable(today: LocalDate): Boolean =
        onceADayAllows(visitFriends, visitFriendsOnceADay, visitFriendsLastDate, today)

    /** 记录的日期解析失败时放行，同 WPF */
    private fun onceADayAllows(
        enabled: Boolean,
        onceADay: Boolean,
        lastDate: String,
        today: LocalDate,
    ): Boolean {
        if (!enabled || !onceADay) return enabled
        val last = runCatching { LocalDate.parse(lastDate) }.getOrNull() ?: return true
        return today.isAfter(last)
    }
}
