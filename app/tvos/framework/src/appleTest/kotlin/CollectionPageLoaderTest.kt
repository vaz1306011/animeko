/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.tvos

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals

class CollectionPageLoaderTest {
    private var server = (1..417).toList()
    private val requests = mutableListOf<Int>()
    private var running = 0
    private var maxRunning = 0
    private val loader = CollectionPageLoader<Int>({ it }) { offset, limit ->
        requests += offset
        maxRunning = maxOf(maxRunning, ++running)
        delay(100)
        running--
        server.drop(offset).take(limit)
    }

    @Test
    fun `refresh loads the prepared count at once`() = runTest {
        loader.prepareRefresh(417)
        assertEquals(server, loader.load(0))
        assertEquals(14, requests.size)
        assertEquals(4, maxRunning)
        assertEquals((1..30).toList(), loader.load(0))
    }

    @Test
    fun `extra item in the database does not skip items`() = runTest {
        // 数据库中有前 120 个条目和一个单独取得的条目
        val database = (1..120).toSet() + 400
        assertEquals((1..150).toSet() + 400, (database + loader.load(database.size)).filter { it <= 150 || it == 400 }.toSet())
    }

    @Test
    fun `loads the whole list and ends`() = runTest {
        for (size in listOf(1, 30, 389, 390, 391, 417, 420)) {
            server = (1..size).toList()
            for (extra in listOf(emptySet(), setOf(size), setOf(-1))) {
                val database = loader.load(0).toMutableSet().apply { addAll(extra) }
                var isEnd = size < 30
                var count = 0
                while (!isEnd) {
                    val page = loader.load(database.size)
                    database += page
                    isEnd = page.size < 30
                    check(++count < 50) { "never ends: $size, $extra" }
                }
                assertEquals(server.toSet() + extra, database, "$size, $extra")
            }
        }
    }

    @Test
    fun `ends when the server repeats an item`() = runTest {
        server = (1..359).toList() + 359
        val database = loader.load(0).toMutableSet()
        var count = 0
        do {
            val page = loader.load(database.size)
            database += page
            check(++count < 50) { "never ends" }
        } while (page.size >= 30)
        assertEquals((1..359).toSet(), database)
    }

    @Test
    fun `continues after a page without new items`() = runTest {
        server = (1..90) + (61..90) + (31..60) + (91..100)
        val database = loader.load(0).toMutableSet()
        var count = 0
        do {
            val page = loader.load(database.size)
            database += page
            check(++count < 50) { "never ends" }
        } while (page.size >= 30)
        assertEquals((1..100).toSet(), database)
    }
}
