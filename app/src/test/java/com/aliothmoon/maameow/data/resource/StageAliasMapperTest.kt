package com.aliothmoon.maameow.data.resource

import org.junit.Assert.assertEquals
import org.junit.Test

class StageAliasMapperTest {

    /**
     * 中文输入法敲「1-7」送上来的是全角连字符，不归一化就会存进一个 MaaCore 认不出的关卡码
     */
    @Test
    fun fullWidthStageCode_isNormalized() {
        assertEquals("1-7", StageAliasMapper.mapToStageCode("1－7"))
    }

    @Test
    fun fullWidthAlias_isStillMapped() {
        assertEquals("CE", StageAliasMapper.mapToStageCode("ＣＥ"))
        assertEquals("CE", StageAliasMapper.mapToStageCode("ce", listOf("ICE-1")))
    }

    @Test
    fun fullWidthStageCode_matchesAvailableStages() {
        assertEquals("CE-6", StageAliasMapper.mapToStageCode("ＣＥ－６", listOf("CE")))
    }

    @Test
    fun chineseAlias_isStillMapped() {
        assertEquals("CE", StageAliasMapper.mapToStageCode("龙门币"))
        assertEquals("LS", StageAliasMapper.mapToStageCode("狗粮"))
    }

    @Test
    fun unknownStage_isOnlyUppercased() {
        assertEquals("XX-9", StageAliasMapper.mapToStageCode("xx-9"))
    }

    /** Core 区分大小写匹配 SSReopen- 前缀 */
    @Test
    fun ssReopen_keepsCorePrefixCase() {
        assertEquals("SSReopen-IC", StageAliasMapper.mapToStageCode("SSReopen-IC"))
        assertEquals("SSReopen-IC", StageAliasMapper.mapToStageCode("ssreopen-ic", listOf("CE", "IC-8")))
        assertEquals("SSReopen-IC", StageAliasMapper.mapToStageCode("ＳＳＲｅｏｐｅｎ－ＩＣ"))
    }

    @Test
    fun blank_isReturnedAsIs() {
        assertEquals("", StageAliasMapper.mapToStageCode(""))
    }
}
