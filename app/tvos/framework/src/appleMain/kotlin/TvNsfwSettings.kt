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
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import me.him188.ani.app.data.models.preference.NsfwMode
import me.him188.ani.app.data.repository.user.SettingsRepository
import me.him188.ani.utils.coroutines.childScope

/** 列表中如何显示 NSFW 条目 */
enum class TvNsfwMode(internal val upstream: NsfwMode) {
    HIDE(NsfwMode.HIDE),

    /** 显示条目, 但模糊封面 */
    BLUR(NsfwMode.BLUR),
    DISPLAY(NsfwMode.DISPLAY),
}

/**
 * 读取和修改 NSFW 内容的显示方式. 设置由所有账号共用. 不再使用时必须 [close].
 *
 * 必须在主线程使用, 回调也在主线程执行. [close] 之前的修改总会保存.
 */
class TvNsfwSettings(
    application: TvApplication,
    onUpdate: (TvNsfwMode) -> Unit,
) {
    private val settings = application.koin.get<SettingsRepository>()
    private val writeScope = application.scope
    private val scope: CoroutineScope = application.scope.childScope()

    init {
        scope.launch(Dispatchers.Main) {
            settings.nsfwModeFlow.collect { mode -> onUpdate(TvNsfwMode.entries.first { it.upstream == mode }) }
        }
    }

    fun setMode(mode: TvNsfwMode) {
        writeScope.launch(Dispatchers.Main) {
            settings.uiSettings.update { copy(searchSettings = searchSettings.copy(nsfwMode = mode.upstream)) }
        }
    }

    fun close() = scope.cancel()
}
