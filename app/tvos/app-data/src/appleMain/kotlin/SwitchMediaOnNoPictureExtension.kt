/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.player.extension

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import me.him188.ani.app.domain.episode.EpisodeSession
import me.him188.ani.app.domain.mediasource.GetMediaSelectorSourceTiersUseCase
import me.him188.ani.app.domain.settings.GetMediaSelectorSettingsFlowUseCase
import me.him188.ani.app.domain.settings.GetVideoScaffoldConfigUseCase
import org.koin.core.Koin

/**
 * 视频没有画面时, 与播放失败一样自动换源. [SwitchMediaOnPlayerErrorExtension] 只处理播放器报错的情况,
 * 而 AVFoundation 无法解码视频时不报错, 只播放声音.
 *
 * @param noPictureMediaId 没有画面的资源的 ID. 没有时为 `null`
 */
class SwitchMediaOnNoPictureExtension private constructor(
    private val noPictureMediaId: Flow<String?>,
    koin: Koin,
) : PlayerExtension("SwitchMediaOnNoPictureExtension") {
    private val getConfig: GetVideoScaffoldConfigUseCase by koin.inject()
    private val getSelectorSettings: GetMediaSelectorSettingsFlowUseCase by koin.inject()
    private val getSourceTiers: GetMediaSelectorSourceTiersUseCase by koin.inject()

    override fun onStart(episodeSession: EpisodeSession, backgroundTaskScope: ExtensionBackgroundTaskScope) {
        val handler = PlayerLoadErrorHandler(
            getPreferKind = { getSelectorSettings().first().preferKind },
            getSourceTiers = { getSourceTiers().first() },
        )
        val bundles = episodeSession.fetchSelectFlow.filterNotNull()
        backgroundTaskScope.launch("NoPictureListener") {
            // 其他原因导致换源时, 也不再选择之前的资源
            launch { handler.observeMediaSelectorBlacklist(bundles.map { it.mediaSelector }) }
            bundles.collectLatest { bundle ->
                val selector = bundle.mediaSelector
                // 换源后会重置为 null, 不能因此取消正在进行的处理
                noPictureMediaId.filterNotNull().collect { mediaId ->
                    if (selector.selected.value?.mediaId == mediaId && getConfig().first().autoSwitchMediaOnPlayerError) {
                        handler.handleError(bundle.mediaFetchSession, selector)
                    }
                }
            }
        }
    }

    class Factory(
        private val noPictureMediaId: Flow<String?>,
    ) : EpisodePlayerExtensionFactory<SwitchMediaOnNoPictureExtension> {
        override fun create(context: PlayerExtensionContext, koin: Koin) =
            SwitchMediaOnNoPictureExtension(noPictureMediaId, koin)
    }
}
