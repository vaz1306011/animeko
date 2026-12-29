/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.player.extension

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.withIndex
import kotlinx.coroutines.launch
import me.him188.ani.app.domain.episode.EpisodeSession
import me.him188.ani.app.domain.mediasource.GetMediaSelectorSourceTiersUseCase
import me.him188.ani.app.domain.settings.GetMediaSelectorSettingsFlowUseCase
import me.him188.ani.app.domain.settings.GetVideoScaffoldConfigUseCase
import org.koin.core.Koin
import org.openani.mediamp.MediaStatus
import org.openani.mediamp.PlayerState
import kotlin.time.Duration.Companion.seconds

/**
 * 视频没有画面时, 与播放失败一样自动换源. [SwitchMediaOnPlayerErrorExtension] 只处理播放器报错的情况.
 *
 * - AVFoundation 无法解码视频时只播放声音, 由界面通过 [noPictureMediaId] 通知.
 * - 打开视频后一直不能开始播放, 例如服务器的速度过低. 换源前继续加载, 没有其他资源时稍后再试.
 *
 * @param noPictureMediaId 没有画面的资源的 ID. 没有时为 `null`
 * @param manualMediaId 用户在播放时手动选择的资源的 ID, 加载过久时不更换它
 */
class SwitchMediaOnNoPictureExtension private constructor(
    private val context: PlayerExtensionContext,
    private val noPictureMediaId: Flow<String?>,
    private val manualMediaId: StateFlow<String?>,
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
                suspend fun switchFrom(mediaId: String) {
                    if (selector.selected.value?.mediaId == mediaId && getConfig().first().autoSwitchMediaOnPlayerError) {
                        handler.handleError(bundle.mediaFetchSession, selector)
                    }
                }
                launch {
                    selector.selected.filterNotNull().withIndex().collectLatest { (index, media) ->
                        // 网络本身较慢时, 更换数据源没有帮助
                        if (index >= MAX_SLOW_SWITCHES) return@collectLatest
                        repeatUntilPlaying(context.player.state) {
                            val trigger = PlayerLoadErrorHandler.errorTrigger(
                                context.videoLoadingStateFlow.first(), context.player.state.value,
                            )
                            // 播放失败由 SwitchMediaOnPlayerErrorExtension 处理
                            if (trigger == null && media.mediaId != manualMediaId.value) switchFrom(media.mediaId)
                        }
                    }
                }
                // 换源后会重置为 null, 不能因此取消正在进行的处理
                noPictureMediaId.filterNotNull().collect { switchFrom(it) }
            }
        }
    }

    class Factory(
        private val noPictureMediaId: Flow<String?>,
        private val manualMediaId: StateFlow<String?>,
    ) : EpisodePlayerExtensionFactory<SwitchMediaOnNoPictureExtension> {
        override fun create(context: PlayerExtensionContext, koin: Koin) =
            SwitchMediaOnNoPictureExtension(context, noPictureMediaId, manualMediaId, koin)
    }

    private companion object {
        /** 每集因为加载过久而更换资源的次数上限 */
        private const val MAX_SLOW_SWITCHES = 2
    }
}

internal const val SLOW_LOADING_SECONDS = 12

/** 每隔 [SLOW_LOADING_SECONDS] 执行一次 [action], 直到视频首次可以播放. 之后的缓冲不再处理. */
internal suspend fun repeatUntilPlaying(player: Flow<PlayerState>, action: suspend () -> Unit) = coroutineScope {
    val job = launch {
        while (true) {
            // 逐秒计时, 避免把 App 挂起的时间计算在内
            repeat(SLOW_LOADING_SECONDS) { delay(1.seconds) }
            action()
        }
    }
    // 刚打开视频时, 可能在缓冲之前短暂处于播放状态
    player.map { it.mediaStatus == MediaStatus.Ready && !it.isBuffering }.debounce(1.seconds).first { it }
    job.cancelAndJoin()
}
