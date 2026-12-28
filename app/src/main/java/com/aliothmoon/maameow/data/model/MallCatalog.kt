package com.aliothmoon.maameow.data.model

internal enum class MallList { PRIORITY, BLACKLIST }

internal enum class MallCategory { TRAINING, MATERIAL, OTHER }

/** 信用交易所的常规商品。配置沿用中文名，显示和下发按同一物品 ID 取游戏客户端名称。 */
internal class MallCatalog(lookup: (String) -> String? = { null }) {
    data class Item(val id: String, val key: String, val name: String, val category: MallCategory)

    // 分组绑定物品 ID，不依赖当前游戏语言。登记顺序即「全部」的显示顺序。
    val items = buildList<Item> {
        fun group(category: MallCategory, vararg products: Pair<String, String>) {
            for ((id, key) in products) {
                add(Item(id, key, lookup(id)?.takeIf { it.isNotBlank() } ?: key, category))
            }
        }
        group(
            MallCategory.OTHER,
            "7001" to "招聘许可", "4001" to "龙门币", "7002" to "加急许可",
            "3003" to "赤金", "3401" to "家具零件",
        )
        group(
            MallCategory.TRAINING,
            "2001" to "基础作战记录", "2002" to "初级作战记录",
            "3301" to "技巧概要·卷1", "3302" to "技巧概要·卷2",
        )
        group(
            MallCategory.MATERIAL,
            "3112" to "碳", "3113" to "碳素",
            "30011" to "源岩", "30012" to "固源岩",
            "30021" to "代糖", "30022" to "糖",
            "30031" to "酯原料", "30032" to "聚酸酯",
            "30041" to "异铁碎片", "30042" to "异铁",
            "30051" to "双酮", "30052" to "酮凝集",
            "30061" to "破损装置", "30062" to "装置",
        )
    }

    private val byKey = items.associateBy { it.key }
    private val byName = items.associateBy { it.name }

    fun nameOf(key: String): String = byKey[key]?.name ?: key

    fun idOf(key: String): String? = byKey[key]?.id

    /** 旧版默认的「家具」指家具零件。未识别的手填关键词仍可显示、删除和下发。 */
    fun keys(values: List<String>): List<String> = values.mapNotNull { value ->
        when (val name = value.trim()) {
            "" -> null
            "家具", "傢俱" -> "家具零件"
            else -> byName[name]?.key ?: name
        }
    }.distinct()

    // Core 用子串匹配。比如「碳」已在黑名单时，优先购买也不能再选「碳素」。
    fun canAdd(config: MallConfig, target: MallList, item: Item): Boolean {
        if (!config.shopping || item.key in config.buyFirst || item.key in config.blacklist) return false
        val opposite = if (target == MallList.PRIORITY) config.blacklist else config.buyFirst
        return opposite.none { key ->
            val other = nameOf(key)
            other in item.name || item.name in other
        }
    }

    fun choices(config: MallConfig, target: MallList): List<Item> =
        items.filter { canAdd(config, target, it) }

    fun add(config: MallConfig, target: MallList, item: Item): MallConfig {
        val current = config.normalized(this)
        if (item !in items || !canAdd(current, target, item)) return current
        return when (target) {
            MallList.PRIORITY -> current.copy(buyFirst = current.buyFirst + item.key)
            MallList.BLACKLIST -> current.copy(blacklist = current.blacklist + item.key)
        }
    }
}
