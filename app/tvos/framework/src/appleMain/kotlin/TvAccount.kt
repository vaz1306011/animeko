/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.tvos

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import me.him188.ani.app.data.models.user.calculateDisplay
import me.him188.ani.app.data.repository.user.UserRepository
import me.him188.ani.app.data.repository.user.AccessTokenSession
import me.him188.ani.app.domain.session.SessionManager
import me.him188.ani.app.domain.session.auth.QrLoginPoller
import me.him188.ani.app.domain.session.auth.QrLoginProgress
import me.him188.ani.utils.coroutines.childScope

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
                        TvUser(info?.calculateDisplay()?.title.orEmpty(), info?.avatarUrl)
                    }
                }
                .collect { onUpdate(it) }
        }
    }

    /** 退出登录. 本机的收藏和观看记录会保留. */
    fun logout() {
        application.scope.launch { userRepository.clearSelfInfo() }
    }

    fun close() = scope.cancel()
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
    FAILED,
}

class TvQrLoginState(
    val status: TvQrLoginStatus,
    /** 二维码的内容. 只在 [TvQrLoginStatus.WAITING] 和 [TvQrLoginStatus.SCANNED] 时不为 `null` */
    val qrContent: String?,
    /** 扫码的用户 */
    val nickname: String?,
)

/** 扫码登录. 二维码过期时自动换新. 不再使用时必须 [close]. 回调在主线程执行. */
class TvQrLogin(
    application: TvApplication,
    deviceName: String,
    onUpdate: (TvQrLoginState) -> Unit,
) {
    private val scope: CoroutineScope = application.scope.childScope()

    init {
        scope.launch(Dispatchers.Main) {
            QrLoginPoller(application.koin.get(), deviceName).run()
                .map { it.toTvState() }
                .collect { onUpdate(it) }
        }
    }

    fun close() = scope.cancel()

    private fun QrLoginProgress.toTvState() = when (this) {
        QrLoginProgress.Loading -> TvQrLoginState(TvQrLoginStatus.LOADING, null, null)
        is QrLoginProgress.Waiting -> TvQrLoginState(TvQrLoginStatus.WAITING, qrContent, null)
        is QrLoginProgress.Scanned -> TvQrLoginState(TvQrLoginStatus.SCANNED, qrContent, nickname)
        QrLoginProgress.Approved -> TvQrLoginState(TvQrLoginStatus.APPROVED, null, null)
        QrLoginProgress.Rejected -> TvQrLoginState(TvQrLoginStatus.REJECTED, null, null)
        is QrLoginProgress.Failed -> TvQrLoginState(TvQrLoginStatus.FAILED, null, null)
    }
}
