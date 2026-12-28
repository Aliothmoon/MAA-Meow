package com.aliothmoon.maameow.data.resource

import com.aliothmoon.maameow.domain.models.ClientResourceProfile
import com.aliothmoon.maameow.utils.JsonUtils
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber

/**
 * see ItemListHelper
 */
class ItemHelper(
    private val fileSystem: MaaFileSystem
) {
    private val json = JsonUtils.common

    private val _items = MutableStateFlow<Map<String, ItemInfo>>(emptyMap())
    private val _dropItems = MutableStateFlow<List<ItemInfo>>(emptyList())

    /** 商品 OCR 关键词只取该服的原始索引，不能使用合并表里其他语言的兜底名称。 */
    data class ClientIndex(val client: String, val entries: Map<String, ItemInfo>) {
        fun forClient(clientType: String): Map<String, ItemInfo> =
            if (client == ClientResourceProfile.metadataClient(clientType)) entries else emptyMap()
    }

    private val _clientIndex = MutableStateFlow(ClientIndex(DEFAULT_CLIENT, emptyMap()))
    val clientIndex = _clientIndex.asStateFlow()

    /** (itemId -> ItemInfo) */
    val items: StateFlow<Map<String, ItemInfo>> = _items.asStateFlow()

    /** 关卡可掉落物品，对齐 WPF FightSettingsUserControlModel._excludedValues */
    val dropItems: StateFlow<List<ItemInfo>> = _dropItems.asStateFlow()

    /**
     * 关卡不可掉落的材料排除列表
     * see FightSettingsUserControlModel._excludedValues
     */
    companion object {
        private const val INDEX_JSON = "item_index.json"

        /** 没有独立资源档的客户端，只有根目录那一份索引 */
        const val DEFAULT_CLIENT = "Official"

        /** 有 global 资源档的客户端，从 [ResourceDataManager] 的目录表反推，不另抄名单 */
        private val GLOBAL_CLIENTS: Set<String> = ResourceDataManager.CLIENT_LANGUAGE_MAPPER
            .filterValues { language ->
                ResourceDataManager.CLIENT_DIRECTORY_MAPPER[language].orEmpty().isNotEmpty()
            }
            .keys

        private val excludedValues = setOf(
            "3213", "3223", "3233", "3243", // 双芯片
            "3253", "3263", "3273", "3283", // 双芯片
            "7001", "7002", "7003", "7004", // 许可
            "4004", "4005",                 // 凭证
            "3105", "3131", "3132", "3133", // 龙骨/加固建材
            "6001",                         // 演习券
            "3141", "4002",                 // 家具零件/源石
            "32001",                        // 芯片助剂
            "30115",                        // 聚合剂
            "30125",                        // 双极纳米片
            "30135",                        // D32钢
            "30145",                        // 晶体电子单元
            "30155",                        // 烧结核凝晶
            "30165",                        // 重相位对映体
        )
    }

    /**
     * 读取物品索引：根目录与客户端两份取并集，同 ID 以客户端为准，缺的退回根目录中文名
     *
     * 只在同一资源档内沿用上次成功的数据。换服失败时不可沿用旧服的商品名。
     *
     * @return 是否读到了当前资源档的非空原始索引
     */
    fun load(clientType: String = DEFAULT_CLIENT): Boolean {
        val client = ClientResourceProfile.metadataClient(clientType)
        val sameClient = _clientIndex.value.client == client
        val base = readIndex(INDEX_JSON)
        val global = client in GLOBAL_CLIENTS
        val local = if (global) readIndex("global/$client/resource/$INDEX_JSON") else base
        // 同服重试时，原表加载失败不要降级已有翻译，两份都失败也不要清空仅有的根表。
        if (sameClient && local.isEmpty() && (base.isEmpty() || _clientIndex.value.entries.isNotEmpty())) {
            return false
        }

        _clientIndex.value = ClientIndex(client, local)
        val parsed = if (global) base + local else base
        if (parsed.isEmpty()) {
            Timber.w("物品索引为空（客户端 %s），物品名将回退为 ID", client)
        }
        if (parsed != _items.value) {
            _items.value = parsed
            _dropItems.value = parsed.values
                .filter { it.id.all { c -> c.isDigit() } }  // WPF: int.TryParse
                .filter { it.id !in excludedValues }
                .sortedBy { it.id }  // WPF: string.Compare Ordinal
        }
        return local.isNotEmpty()
    }

    fun getItemInfo(itemId: String): ItemInfo? {
        return _items.value[itemId]
    }

    fun itemsFor(clientType: String): Map<String, ItemInfo> = _clientIndex.value.forClient(clientType)

    private fun readIndex(relPath: String): Map<String, ItemInfo> {
        return try {
            val content = fileSystem.readUtf8(relPath) ?: return emptyMap()
            val entries: Map<String, ItemJsonEntry> = json.decodeFromString(content)
            entries.mapValues { (id, entry) ->
                ItemInfo(
                    id = id,
                    name = entry.name,
                    icon = entry.icon,
                    sortId = entry.sortId,
                    classifyType = entry.classifyType ?: ""
                )
            }
        } catch (e: Exception) {
            Timber.e(e, "解析物品索引失败: %s", relPath)
            emptyMap()
        }
    }
}
