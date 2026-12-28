/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.tvos

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import me.him188.ani.app.data.models.user.SelfInfo
import me.him188.ani.app.data.models.user.calculateDisplay
import me.him188.ani.app.data.network.AniApiProvider
import me.him188.ani.app.data.persistent.MemoryDataStore
import me.him188.ani.app.data.repository.user.AccessTokenSession
import me.him188.ani.app.data.repository.user.DefaultQrLoginRepository
import me.him188.ani.app.data.repository.user.TokenRepository
import me.him188.ani.app.data.repository.user.TokenSave
import me.him188.ani.app.data.repository.user.UserRepository
import me.him188.ani.app.domain.session.SessionManager
import me.him188.ani.app.domain.session.auth.QrLoginPoller
import me.him188.ani.app.domain.session.auth.QrLoginProgress
import me.him188.ani.utils.coroutines.childScope
import me.him188.ani.utils.logging.logger
import me.him188.ani.utils.logging.warn

class TvUser(
    /** 用户信息尚未加载时为空 */
    val name: String,
    val avatarUrl: String?,
)

/**
 * 观察登录状态. 不再使用时必须 [close]. 回调在主线程执行.
 *
 * @param onUpdate 没有登录时参数为 `null`
 */
class TvAccount(
    private val application: TvApplication,
    onUpdate: (TvUser?) -> Unit,
) {
    private val koin = application.koin
    private val userRepository = koin.get<UserRepository>()
    private val scope: CoroutineScope = application.scope.childScope()

    init {
        scope.launch(Dispatchers.Main) {
            @OptIn(ExperimentalCoroutinesApi::class)
            koin.get<SessionManager>().sessionFlow
                .map { it is AccessTokenSession }
                .distinctUntilChanged()
                .flatMapLatest { isLoggedIn ->
                    if (!isLoggedIn) return@flatMapLatest flowOf(null)
                    userRepository.selfInfoFlow.map { info ->
                        if (info != null) saveAccountInfo(info)
                        TvUser(info?.calculateDisplay()?.title.orEmpty(), info?.avatarUrl)
                    }
                }
                .collect { onUpdate(it) }
        }
    }

    /** 账号列表需要显示没有启动的账号, 因此单独保存一份用户信息 */
    private fun saveAccountInfo(info: SelfInfo) {
        application.storage.saveAccount(
            TvSavedAccount(
                id = application.accountId,
                userId = info.id.toString(),
                name = info.calculateDisplay().title,
                avatarUrl = info.avatarUrl,
            ),
        )
    }

    fun close() = scope.cancel()
}

/** 切换和移除账号. 必须在主线程使用, 回调也在主线程执行. */
class TvAccountSwitcher {
    private val scope = MainScope()

    /**
     * 停止 [application], 并使用 [accountId] 重新启动. 调用前界面必须停止使用 [application].
     */
    fun switchAccount(application: TvApplication, accountId: String, onStarted: (TvApplication) -> Unit) {
        scope.launch {
            application.stop()
            application.storage.currentAccountId = accountId
            onStarted(startTvApplication(application.storage))
        }
    }

    /**
     * 删除 [application] 的账号在本机的所有数据, 并切换到其他账号. 没有其他账号时切换到新的游客.
     * 调用前界面必须停止使用 [application].
     */
    fun removeCurrentAccount(application: TvApplication, onStarted: (TvApplication) -> Unit) {
        scope.launch {
            application.stop()
            val storage = application.storage
            val next = storage.accounts.firstOrNull { it.id != application.accountId }
            storage.currentAccountId = next?.id ?: storage.newAccountId()
            try {
                storage.deleteAccount(application.accountId)
            } catch (e: Exception) {
                // 已经切换到其他账号, 仍需要启动它
                logger.warn(e) { "Failed to delete account" }
            }
            onStarted(startTvApplication(storage))
        }
    }

    private companion object {
        private val logger = logger<TvAccountSwitcher>()
    }
}

enum class TvQrLoginStatus {
    /** 正在创建二维码 */
    LOADING,

    /** 等待扫码 */
    WAITING,

    /** 已扫码, 等待在手机上确认 */
    SCANNED,

    /** 登录成功, 会话已保存 */
    APPROVED,
    REJECTED,

    /** 获取二维码或保存会话失败 */
    FAILED,
}

class TvQrLoginState(
    val status: TvQrLoginStatus,
    /** 二维码的内容. 只在 [TvQrLoginStatus.WAITING] 和 [TvQrLoginStatus.SCANNED] 时不为 `null` */
    val qrContent: String?,
    /** 扫码的用户 */
    val nickname: String?,
    /** 登录成功的账号的 ID, 与当前账号不同时需要切换. 只在 [TvQrLoginStatus.APPROVED] 时不为 `null` */
    val accountId: String? = null,
)

/**
 * 扫码登录. 二维码过期时自动换新. 不再使用时必须 [close]. 回调在主线程执行.
 *
 * 每个用户使用自己的账号目录: 已添加过的用户更新原来的账号; 当前账号从未登录过时登录到当前账号,
 * 并保留游客的观看记录; 其他情况添加新账号.
 */
class TvQrLogin(
    private val application: TvApplication,
    deviceName: String,
    onUpdate: (TvQrLoginState) -> Unit,
) {
    private val scope: CoroutineScope = application.scope.childScope()

    private val storage = application.storage

    // 登录成功后才知道是哪个用户, 因此先保存在内存中, 不影响当前账号
    private val tokens = TokenRepository(MemoryDataStore(TokenSave.Initial))
    private var userId: String? = null
    private var nickname: String? = null

    init {
        val sessionManager = SessionManager(
            tokens,
            scope,
            refreshSession = { error("Temporary session must not be refreshed") },
            newLoginListener = { userId = it },
        )
        val repository = DefaultQrLoginRepository(application.koin.get<AniApiProvider>().qrLoginApi, sessionManager)
        scope.launch(Dispatchers.Main) {
            QrLoginPoller(repository, deviceName).run().collect { progress ->
                if (progress is QrLoginProgress.Scanned) nickname = progress.nickname
                onUpdate(if (progress == QrLoginProgress.Approved) saveApprovedLogin() else progress.toTvState())
            }
        }
    }

    fun close() = scope.cancel()

    private suspend fun saveApprovedLogin(): TvQrLoginState = try {
        TvQrLoginState(TvQrLoginStatus.APPROVED, null, null, saveLogin())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.warn(e) { "Failed to save login" }
        TvQrLoginState(TvQrLoginStatus.FAILED, null, null)
    }

    /** @return 账号的 ID */
    private suspend fun saveLogin(): String {
        val userId = checkNotNull(userId) { "Login succeeded without a user id" }
        val save = tokens.getTokenSaveSnapshot()
        val session = tokens.session.first() as AccessTokenSession
        val currentSessionManager = application.koin.get<SessionManager>()

        val accounts = storage.accounts
        val existing = accounts.find { it.userId == userId }
        val current = accounts.first { it.id == application.accountId }
        val account = when {
            existing != null -> existing
            current.userId == null && storage.getAccountStores(current.id).tokenStore.data.first().accessTokens == null ->
                TvSavedAccount(current.id, userId, nickname.orEmpty())

            else -> TvSavedAccount(storage.newAccountId(), userId, nickname.orEmpty())
        }
        if (account.id == current.id) {
            currentSessionManager.setSession(session, checkNotNull(save.refreshToken), userId = userId)
        } else {
            TokenRepository(storage.getAccountStores(account.id).tokenStore).restoreFromTokenSave(save)
        }
        storage.saveAccount(account)
        return account.id
    }

    private fun QrLoginProgress.toTvState() = when (this) {
        QrLoginProgress.Loading -> TvQrLoginState(TvQrLoginStatus.LOADING, null, null)
        is QrLoginProgress.Waiting -> TvQrLoginState(TvQrLoginStatus.WAITING, qrContent, null)
        is QrLoginProgress.Scanned -> TvQrLoginState(TvQrLoginStatus.SCANNED, qrContent, nickname)
        QrLoginProgress.Approved -> TvQrLoginState(TvQrLoginStatus.APPROVED, null, null)
        QrLoginProgress.Rejected -> TvQrLoginState(TvQrLoginStatus.REJECTED, null, null)
        is QrLoginProgress.Failed -> TvQrLoginState(TvQrLoginStatus.FAILED, null, null)
    }

    private companion object {
        private val logger = logger<TvQrLogin>()
    }
}
