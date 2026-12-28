/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.tvos

import kotlin.uuid.Uuid
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.him188.ani.app.data.network.AniApiProvider
import me.him188.ani.app.data.persistent.PlatformDataStoreManager
import me.him188.ani.app.data.persistent.createPlatformDataStoreManager
import me.him188.ani.app.data.persistent.dataStores
import me.him188.ani.app.data.persistent.database.AniDatabase
import me.him188.ani.app.data.repository.media.EpisodePreferencesRepository
import me.him188.ani.app.data.repository.media.EpisodePreferencesRepositoryImpl
import me.him188.ani.app.data.repository.media.ManualBrowseMemoryRepository
import me.him188.ani.app.data.repository.media.ManualBrowseMemoryRepositoryImpl
import me.him188.ani.app.data.repository.player.EpisodePlayHistoryRepository
import me.him188.ani.app.data.repository.player.EpisodePlayHistoryRepositoryImpl
import me.him188.ani.app.data.repository.player.PlaybackHistorySyncer
import me.him188.ani.app.data.repository.user.TokenRepository
import me.him188.ani.app.data.repository.user.UserRepository
import me.him188.ani.app.domain.media.selector.ManualSourceStore
import me.him188.ani.app.domain.media.selector.MediaSelectorEventSavePreferenceUseCase
import me.him188.ani.app.domain.media.selector.eventHandling
import me.him188.ani.app.platform.IosContext
import me.him188.ani.app.platform.IosContextFiles
import me.him188.ani.utils.io.SystemPath
import me.him188.ani.utils.io.createDirectories
import me.him188.ani.utils.io.deleteRecursively
import me.him188.ani.utils.io.exists
import me.him188.ani.utils.io.list
import me.him188.ani.utils.io.moveTo
import me.him188.ani.utils.io.name
import me.him188.ani.utils.io.readText
import me.him188.ani.utils.io.resolve
import me.him188.ani.utils.io.writeText
import me.him188.ani.utils.logging.logger
import me.him188.ani.utils.logging.warn
import org.koin.core.module.Module
import org.koin.dsl.module

/**
 * 本机数据的存放位置. 一台电视可以保存多个账号, 每个账号 (包括游客) 有自己的目录.
 *
 * ```
 * data/
 *   datastores/          所有账号共用: 播放器和弹幕设置, 数据源, 安装 ID 等
 *   current-account      当前账号的 ID
 *   accounts.json        已添加的账号
 *   accounts/<ID>/       账号独有: 登录状态, 数据库 (收藏, 观看进度, 搜索历史等), 选源偏好
 *   removed-accounts/    已移除, 但还没有删除完的账号
 * ```
 *
 * 目录 ID 只使用一次: 移除账号后, 同一用户再次登录会使用新的目录.
 *
 * 必须在主线程使用.
 *
 * 共用的数据由 [deviceContext] 的 [dataStores] 提供, 账号独有的数据由 [createAccountContext] 的上下文提供.
 */
internal class TvAccountStorage(
    cacheDir: SystemPath,
    private val dataDir: SystemPath,
) {
    val deviceContext = IosContext(IosContextFiles(cacheDir, dataDir))

    private val currentAccountFile = dataDir.resolve("current-account")

    private val accountsFile = dataDir.resolve("accounts.json")
    private val accountsDir = dataDir.resolve("accounts")
    private val removedAccountsDir = dataDir.resolve("removed-accounts")

    // 同一个文件在进程内只能有一个 DataStore, 切换回之前的账号时必须使用原来的实例
    private val accountStores = mutableMapOf<String, PlatformDataStoreManager>()

    /** 进程内已经打开的数据库. 重新使用同一实例, 避免对同一文件打开多个连接池. */
    val openedDatabases = mutableMapOf<String, AniDatabase>()

    /** 当前账号的 ID. 从未选择过账号时为 [GUEST_ACCOUNT_ID]. */
    var currentAccountId: String
        get() = if (currentAccountFile.exists()) {
            currentAccountFile.readText()
        } else {
            GUEST_ACCOUNT_ID
        }
        set(value) = currentAccountFile.replaceText(value)

    /** 已添加的账号, 按添加顺序. 总是包含当前账号. */
    val accounts: List<TvSavedAccount>
        get() {
            val saved = try {
                readAccounts()
            } catch (e: Exception) {
                logger.warn(e) { "Failed to read saved accounts" }
                findAccountDirs()
            }
            return saved.withCurrent()
        }

    private fun List<TvSavedAccount>.withCurrent(): List<TvSavedAccount> {
        val currentId = currentAccountId
        return if (any { it.id == currentId }) this else this + TvSavedAccount(currentId)
    }

    /** 添加账号, 或更新 ID 相同的账号. */
    fun saveAccount(account: TvSavedAccount) = updateAccounts { accounts ->
        if (accounts.any { it.id == account.id }) {
            accounts.map { if (it.id == account.id) account else it }
        } else {
            accounts + account
        }
    }

    /** 无法读取之前的内容时不写入, 否则会丢失其他账号. */
    private fun updateAccounts(transform: (List<TvSavedAccount>) -> List<TvSavedAccount>) {
        val saved = try {
            readAccounts()
        } catch (e: Exception) {
            logger.warn(e) { "Failed to read saved accounts, keeping the file unchanged" }
            return
        }
        writeAccounts(transform(saved.withCurrent()))
    }

    /** 删除账号的所有数据. 不能删除正在使用的账号. 没有删除完的文件由 [deleteRemovedAccounts] 删除. */
    fun deleteAccount(accountId: String) {
        updateAccounts { accounts -> accounts.filter { it.id != accountId } }
        accountStores.remove(accountId)
        openedDatabases.remove(accountId)
        val dir = accountDir(accountId)
        if (dir.exists()) {
            // 停止后仍在运行的服务可能会写入文件, 使删除中途失败. 先移走整个目录, 使它不再是账号的数据
            removedAccountsDir.createDirectories()
            dir.moveTo(removedAccountsDir.resolve(accountId))
        }
        deleteRemovedAccounts()
    }

    /** 删除已移除的账号留下的文件. 启动时调用, 以完成上次没有完成的删除. */
    fun deleteRemovedAccounts() {
        try {
            if (removedAccountsDir.exists()) removedAccountsDir.deleteRecursively()
        } catch (e: Exception) {
            logger.warn(e) { "Failed to delete removed accounts" }
        }
    }

    fun newAccountId(): String = Uuid.random().toString()

    fun getAccountStores(accountId: String): PlatformDataStoreManager =
        accountStores.getOrPut(accountId) { createAccountContext(accountId).createPlatformDataStoreManager() }

    private fun accountDir(accountId: String): SystemPath {
        // 空的 ID 会指向所有账号的目录
        require(accountId.isNotEmpty()) { "Account id must not be empty" }
        return accountsDir.resolve(accountId)
    }

    /** 没有名称等信息, 切换到账号并加载用户信息后会重新保存. */
    private fun findAccountDirs(): List<TvSavedAccount> =
        if (accountsDir.exists()) accountsDir.list().map { it.name }.sorted().map { TvSavedAccount(it) } else emptyList()

    /** 内容无效时从各账号的目录重建. 无法读取文件时抛出异常. */
    private fun readAccounts(): List<TvSavedAccount> {
        if (!accountsFile.exists()) return emptyList()
        val text = accountsFile.readText()
        return try {
            Json.parseToJsonElement(text).jsonArray.map { element ->
                val fields = element.jsonObject
                fun string(name: String) = fields[name]?.jsonPrimitive?.contentOrNull
                TvSavedAccount(
                    id = string("id")!!,
                    userId = string("userId"),
                    name = string("name").orEmpty(),
                    avatarUrl = string("avatarUrl"),
                )
            }
        } catch (e: Exception) {
            logger.warn(e) { "Saved accounts are invalid" }
            findAccountDirs()
        }
    }

    private fun writeAccounts(accounts: List<TvSavedAccount>) {
        val json = buildJsonArray {
            for (account in accounts) {
                addJsonObject {
                    put("id", account.id)
                    put("userId", account.userId)
                    put("name", account.name)
                    put("avatarUrl", account.avatarUrl)
                }
            }
        }
        accountsFile.replaceText(json.toString())
    }

    /** 替换整个文件, 中断时保留原来的内容. */
    private fun SystemPath.replaceText(text: String) {
        val temporary = dataDir.resolve("$name.tmp")
        temporary.writeText(text)
        temporary.moveTo(this)
    }

    /** 创建账号的上下文. 数据库会保存到此上下文的 `dataDir`. */
    fun createAccountContext(accountId: String): IosContext = IosContext(
        IosContextFiles(
            cacheDir = deviceContext.files.cacheDir,
            dataDir = accountDir(accountId).apply { createDirectories() },
        ),
    )

    private companion object {
        const val GUEST_ACCOUNT_ID = "guest"
        val logger = logger<TvAccountStorage>()
    }
}

class TvSavedAccount internal constructor(
    val id: String,
    /** 从未登录过时为 `null` */
    val userId: String? = null,
    /** 从未登录过时为空 */
    val name: String = "",
    val avatarUrl: String? = null,
)

/**
 * 覆盖上游的绑定, 使用 [accountId] 独有的数据. 必须在上游的 Koin 模块之后加载.
 *
 * 上游增加了保存用户数据的 DataStore 时, 需要在这里增加对应的绑定.
 */
internal fun accountModule(storage: TvAccountStorage, accountId: String): Module {
    // 上游的 Context.dataStores 是进程内唯一的共用实例, 因此账号的 DataStore 单独创建
    val stores = storage.getAccountStores(accountId)
    return module {
        storage.openedDatabases[accountId]?.let { database -> single<AniDatabase> { database } }
        // 上游的实现是 object, 会一直持有首次使用时的 EpisodePreferencesRepository, 切换账号后会写入之前的账号
        single<MediaSelectorEventSavePreferenceUseCase> {
            val repository = get<EpisodePreferencesRepository>()
            MediaSelectorEventSavePreferenceUseCase { mediaSelector, subjectId ->
                mediaSelector.eventHandling.run {
                    savePreferenceOnSelect { repository.setMediaPreference(subjectId, it) }
                }
            }
        }
        single<TokenRepository> { TokenRepository(stores.tokenStore) }
        single<UserRepository> {
            val api = get<AniApiProvider>()
            UserRepository(
                stores.selfInfoStore,
                get(),
                api.userApi,
                api.userAuthApi,
                api.userProfileApi,
                api.bangumiApi,
                api.oauthApi,
                get(),
            )
        }
        single<EpisodePreferencesRepository> {
            EpisodePreferencesRepositoryImpl(
                stores.preferredAllianceStore,
                get<AniDatabase>().preferredWebMediaSourceDao(),
            )
        }
        single { ManualSourceStore(get(), stores.preferredAllianceStore) }
        single<EpisodePlayHistoryRepository> {
            EpisodePlayHistoryRepositoryImpl(
                dataStore = stores.episodeHistoryStore,
                playbackHistoryDao = get<AniDatabase>().playbackHistoryDao(),
                onDirtyChanged = { get<PlaybackHistorySyncer>().requestSync() },
            )
        }
        single<ManualBrowseMemoryRepository> { ManualBrowseMemoryRepositoryImpl(stores.manualBrowseMemoryStore) }
    }
}
