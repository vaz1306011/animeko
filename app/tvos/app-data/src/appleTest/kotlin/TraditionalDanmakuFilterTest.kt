/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.danmaku

import androidx.datastore.preferences.core.emptyPreferences
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import me.him188.ani.app.data.persistent.MemoryDataStore
import me.him188.ani.app.domain.settings.GetDanmakuRegexFilterListFlowUseCase
import me.him188.ani.danmaku.api.DanmakuContent
import me.him188.ani.danmaku.api.DanmakuInfo
import me.him188.ani.danmaku.api.DanmakuLocation
import me.him188.ani.danmaku.api.DanmakuServiceId
import me.him188.ani.danmaku.api.TimeBasedDanmakuSession
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTimedValue

class TraditionalDanmakuFilterTest {
    private fun keep(texts: List<String>): List<String> = TimeBasedDanmakuSession.filterList(
        texts.map {
            DanmakuInfo("", DanmakuServiceId.Animeko, "", DanmakuContent(0, 0, it, DanmakuLocation.NORMAL))
        },
        listOf(TraditionalDanmakuFilter.REGEX),
    ).map { it.text }

    @Test
    fun `blocks traditional chinese`() {
        assertEquals(
            emptyList(),
            keep(listOf("這集作畫太強了", "來了來了", "因爲愛情", "最後一集", "233333 無聊", "A\n這", "什麼")),
        )
    }

    @Test
    fun `keeps text which is not certainly traditional`() {
        val texts = listOf(
            "这集作画太强了", "前方高能", "哈哈哈", "233", "awsl", "",
            // 简繁相同, 或简体也会使用
            "太好看了", "乾隆", "著名", "瞭望", "昇", "囍", "姊姊",
            // 日文
            "無職転生", "進撃の巨人", "愛してる", "東京タワー",
        )
        assertEquals(texts, keep(texts))
    }

    @Test
    fun `filters many danmaku quickly`() {
        val texts = List(10_000) { "这一集的作画真的太棒了吧第${it}次看还是会感动" }
        val (kept, time) = measureTimedValue { keep(texts) }
        println("Filtered ${texts.size} danmaku in $time")
        assertEquals(texts.size, kept.size)
        assertTrue(time < 5.seconds, "took $time")
    }

    @Test
    fun `adds the rule only when enabled`() = runTest {
        val filter = TraditionalDanmakuFilter(MemoryDataStore(emptyPreferences()))
        val rules = filter.applyTo(GetDanmakuRegexFilterListFlowUseCase { flowOf(listOf("a")) })
        assertEquals(listOf("a"), rules().first())
        filter.setEnabled(true)
        assertEquals(listOf("a", TraditionalDanmakuFilter.REGEX), rules().first())
        filter.setEnabled(false)
        assertEquals(listOf("a"), rules().first())
    }
}
