/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.tvos

import kotlinx.io.files.Path
import me.him188.ani.utils.io.createDirectories
import me.him188.ani.utils.io.delete
import me.him188.ani.utils.io.deleteRecursively
import me.him188.ani.utils.io.exists
import me.him188.ani.utils.io.inSystem
import me.him188.ani.utils.io.readText
import me.him188.ani.utils.io.resolve
import me.him188.ani.utils.io.writeText
import platform.Foundation.NSTemporaryDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.uuid.Uuid

class TvAccountStorageTest {
    private val root = Path(NSTemporaryDirectory()).inSystem.resolve(Uuid.random().toString())
    private val dataDir = root.resolve("data").apply { createDirectories() }
    private val accountsFile = dataDir.resolve("accounts.json")
    private val storage = TvAccountStorage(root.resolve("cache").apply { createDirectories() }, dataDir)

    @AfterTest
    fun cleanup() = root.deleteRecursively()

    private fun addAccount(id: String) {
        storage.createAccountContext(id)
        storage.saveAccount(TvSavedAccount(id, "user-$id", id))
    }

    private fun addAccounts() {
        listOf("a", "b", "c").forEach(::addAccount)
        storage.currentAccountId = "a"
    }

    private val ids get() = storage.accounts.map { it.id }.filter { it != "guest" }

    @Test
    fun `invalid list is rebuilt from directories`() {
        addAccounts()
        accountsFile.writeText("[{")
        assertEquals(listOf("a", "b", "c"), ids)

        storage.saveAccount(TvSavedAccount("a", "user-a", "new name"))
        assertEquals(listOf("a", "b", "c"), ids)
        assertEquals("new name", storage.accounts.first().name)
    }

    @Test
    fun `unreadable list is not replaced`() {
        addAccounts()
        accountsFile.delete()
        // 目录无法作为文件读取
        accountsFile.createDirectories()
        assertEquals(listOf("a", "b", "c"), ids)
        storage.saveAccount(TvSavedAccount("a", "user-a", "a"))
        assertEquals(listOf("a", "b", "c"), ids)
    }

    @Test
    fun `deleted account leaves no files`() {
        addAccounts()
        dataDir.resolve("accounts").resolve("b").resolve("token").writeText("secret")
        storage.deleteAccount("b")
        assertEquals(listOf("a", "c"), ids)
        assertFalse(dataDir.resolve("accounts").resolve("b").exists())
        assertFalse(dataDir.resolve("removed-accounts").exists())
        assertFalse("user-b" in accountsFile.readText())
    }

    @Test
    fun `unfinished deletion is completed later`() {
        addAccounts()
        dataDir.resolve("removed-accounts").resolve("d").createDirectories()
        dataDir.resolve("removed-accounts").resolve("d").resolve("token").writeText("secret")
        storage.deleteRemovedAccounts()
        assertFalse(dataDir.resolve("removed-accounts").exists())
        assertEquals(listOf("a", "b", "c"), ids)
    }
}
