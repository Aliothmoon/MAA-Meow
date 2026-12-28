package com.aliothmoon.maameow.data.model

internal enum class MallList { PRIORITY, BLACKLIST }

internal enum class MallCategory { TRAINING, MATERIAL, OTHER }

/** 信用交易所的常规商品。配置沿用中文名，显示和下发按同一物品 ID 取游戏客户端名称。 */
internal class MallCatalog(clientType: String = "Official", lookup: (String) -> String? = { null }) {
    data class Item(val id: String, val key: String, val name: String, val category: MallCategory)

    // 五份 item_index 中的旧商品名。读档时资源可能尚未加载，换服后也需要识别原来的名称。
    private class Preset(
        val id: String, val key: String, val tw: String, val en: String, val jp: String, val kr: String,
    ) {
        fun name(clientType: String) = when (clientType) {
            "txwy" -> tw
            "YoStarEN" -> en
            "YoStarJP" -> jp
            "YoStarKR" -> kr
            else -> key
        }
    }

    private companion object {
        // 登记顺序即「全部」的显示顺序。简中名沿用旧配置的键，外服名只作精确别名和缺表时的兜底。
        val groups = mapOf(
            MallCategory.OTHER to listOf(
                Preset("7001", "招聘许可", "招聘許可", "Recruitment Permit", "求人票", "모집 허가증"),
                Preset("4001", "龙门币", "龍門幣", "LMD", "龍門幣", "용문폐"),
                Preset("7002", "加急许可", "加急許可", "Expedited Plan", "緊急招集票", "즉시 완료 허가증"),
                Preset("3003", "赤金", "赤金", "Pure Gold", "純金", "순금"),
                Preset("3401", "家具零件", "傢俱零件", "Furniture Part", "家具パーツ", "가구 부품"),
            ),
            MallCategory.TRAINING to listOf(
                Preset("2001", "基础作战记录", "基礎作戰記錄", "Drill Battle Record", "入門作戦記録", "기초작전기록"),
                Preset("2002", "初级作战记录", "初級作戰記錄", "Frontline Battle Record", "初級作戦記録", "초급작전기록"),
                Preset("3301", "技巧概要·卷1", "技巧概要·卷1", "Skill Summary - 1", "アーツ学Ⅰ", "스킬개론 제1권"),
                Preset("3302", "技巧概要·卷2", "技巧概要·卷2", "Skill Summary - 2", "アーツ学Ⅱ", "스킬개론 제2권"),
            ),
            MallCategory.MATERIAL to listOf(
                Preset("3112", "碳", "碳", "Carbon Stick", "初級炭素材", "카본"),
                Preset("3113", "碳素", "碳素", "Carbon Brick", "中級炭素材", "카본 번들"),
                Preset("30011", "源岩", "源岩", "Orirock", "源岩鉱", "원암"),
                Preset("30012", "固源岩", "固源岩", "Orirock Cube", "初級源岩", "원암 큐브"),
                Preset("30021", "代糖", "代糖", "Sugar Substitute", "ブドウ糖", "대체당"),
                Preset("30022", "糖", "糖", "Sugar", "初級糖原", "포도당"),
                Preset("30031", "酯原料", "酯原料", "Ester", "エステル原料", "에스테르 원료"),
                Preset("30032", "聚酸酯", "聚酸酯", "Polyester", "初級エステル", "폴리에스테르"),
                Preset("30041", "异铁碎片", "異鐵碎片", "Oriron Shard", "異鉄の欠片", "이철 조각"),
                Preset("30042", "异铁", "異鐵", "Oriron", "初級異鉄", "이철"),
                Preset("30051", "双酮", "雙酮", "Diketon", "アケトン試剤", "디케톤"),
                Preset("30052", "酮凝集", "酮凝集", "Polyketon", "初級アケトン", "아케톤 응집체"),
                Preset("30061", "破损装置", "破損裝置", "Damaged Device", "破損装置", "파손된 장치"),
                Preset("30062", "装置", "裝置", "Device", "初級装置", "장치"),
            ),
        )
        val legacyKeys = buildMap {
            for (group in groups.values) for (p in group) {
                for (name in listOf(p.key, p.tw, p.en, p.jp, p.kr)) put(name, p.key)
            }
        }
    }

    val items = groups.flatMap { (category, group) ->
        group.map { preset ->
            val name = lookup(preset.id)?.takeIf { it.isNotBlank() } ?: preset.name(clientType)
            Item(preset.id, preset.key, name, category)
        }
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
            else -> legacyKeys[name] ?: byName[name]?.key ?: name
        }
    }.distinct()

    // 旧关键词即使互不包含，也可能指向同一件商品，例如「基础」和「作战记录」。
    fun overlaps(left: String, right: String): Boolean {
        val a = nameOf(left)
        val b = nameOf(right)
        return a in b || b in a || items.any { a in it.name && b in it.name }
    }

    fun canAdd(config: MallConfig, target: MallList, item: Item): Boolean {
        if (!config.shopping || item.key in config.buyFirst || item.key in config.blacklist) return false
        val opposite = if (target == MallList.PRIORITY) config.blacklist else config.buyFirst
        return opposite.none { overlaps(it, item.key) }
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
