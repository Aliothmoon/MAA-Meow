package com.aliothmoon.maameow.data.model

/** 只携带本次操作。等到写入时，用当前节点的配置校验商品和改动字段。 */
class MallConfigEdit internal constructor(
    private val clientType: String,
    private val catalog: MallCatalog,
    private val change: MallConfig.() -> MallConfig,
) {
    internal fun applyTo(latest: MallConfig, activeClient: String): MallConfig {
        if (clientType != activeClient) return latest
        val current = latest.normalized(catalog)
        val edited = change(current)
        // 切换设置或拒绝过期操作时，不把当前服隐藏的商品从档案中删掉。
        if (current !== latest && edited.buyFirst == current.buyFirst && edited.blacklist == current.blacklist) {
            return edited.copy(buyFirst = latest.buyFirst, blacklist = latest.blacklist)
        }
        return edited
    }
}

internal fun MallConfig.removeItem(target: MallList, key: String): MallConfig {
    if (!shopping) return this
    return when (target) {
        MallList.PRIORITY -> copy(buyFirst = buyFirst - key)
        MallList.BLACKLIST -> copy(blacklist = blacklist - key)
    }
}

/** 只重排拖动开始时已有且仍未删除的项。其他窗口已调整顺序时，忽略过期的拖动。 */
internal fun MallConfig.reorderPriority(original: List<String>, reordered: List<String>): MallConfig {
    if (!shopping || original == reordered) return this
    val previous = original.toSet()
    if (original.size != previous.size || reordered.size != previous.size || reordered.toSet() != previous) return this
    val remaining = buyFirst.toSet()
    if (buyFirst.filter { it in previous } != original.filter { it in remaining }) return this
    val order = reordered.filter { it in remaining }.iterator()
    return copy(buyFirst = buyFirst.map { if (it in previous) order.next() else it })
}
