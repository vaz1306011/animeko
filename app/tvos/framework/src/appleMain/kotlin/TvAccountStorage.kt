/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.tvos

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
import me.him188.ani.app.platform.IosContext
import me.him188.ani.app.platform.IosContextFiles
import me.him188.ani.utils.io.SystemPath
import me.him188.ani.utils.io.createDirectories
import me.him188.ani.utils.io.exists
import me.him188.ani.utils.io.readText
import me.him188.ani.utils.io.resolve
import me.him188.ani.utils.io.writeText
import org.koin.core.module.Module
import org.koin.dsl.module

/**
 * 本机数据的存放位置. 一台电视可以保存多个账号, 每个账号 (包括游客) 有自己的目录.
 *
 * ```
 * data/
 *   datastores/          所有账号共用: 播放器和弹幕设置, 数据源, 安装 ID 等
 *   current-account      当前账号的 ID
 *   accounts/<ID>/       账号独有: 登录状态, 数据库 (收藏, 观看进度, 搜索历史等), 选源偏好
 * ```
 *
 * 共用的数据由 [deviceContext] 的 [dataStores] 提供, 账号独有的数据由 [createAccountContext] 的上下文提供.
 */
internal class TvAccountStorage(
    cacheDir: SystemPath,
    private val dataDir: SystemPath,
) {
    val deviceContext = IosContext(IosContextFiles(cacheDir, dataDir))

    private val currentAccountFile = dataDir.resolve("current-account")

    /** 当前账号的 ID. 从未选择过账号时为 [GUEST_ACCOUNT_ID]. */
    var currentAccountId: String
        get() = if (currentAccountFile.exists()) {
            currentAccountFile.readText().trim().takeIf(::isValidId) ?: GUEST_ACCOUNT_ID
        } else {
            GUEST_ACCOUNT_ID
        }
        set(value) {
            require(isValidId(value)) { "Invalid account id: $value" }
            currentAccountFile.writeText(value)
        }

    /** 创建账号的上下文. 数据库会保存到此上下文的 `dataDir`. */
    fun createAccountContext(accountId: String): IosContext {
        require(isValidId(accountId)) { "Invalid account id: $accountId" }
        return IosContext(
            IosContextFiles(
                cacheDir = deviceContext.files.cacheDir,
                dataDir = dataDir.resolve("accounts").resolve(accountId).apply { createDirectories() },
            ),
        )
    }

    companion object {
        const val GUEST_ACCOUNT_ID = "guest"

        /** ID 会用作目录名 */
        private fun isValidId(id: String) = id.isNotEmpty() && id.all { it.isLetterOrDigit() || it == '-' }
    }
}

/**
 * 覆盖上游的绑定, 使账号独有的 DataStore 保存到 [accountContext]. 必须在上游的 Koin 模块之后加载.
 *
 * 上游增加了保存用户数据的 DataStore 时, 需要在这里增加对应的绑定.
 */
internal fun accountModule(accountContext: IosContext): Module {
    // 上游的 Context.dataStores 是进程内唯一的共用实例, 因此这里单独创建
    val stores: PlatformDataStoreManager = accountContext.createPlatformDataStoreManager()
    return module {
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
