/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.app.domain.media.hls

import me.him188.ani.utils.ktor.upgradeToHttps
import org.openani.mediamp.source.UriMediaData

/** 用 [upgradeToHttps] 替换视频地址后交给 [delegate], 因为播放器直接请求视频时不经过 App 的 HTTP client. */
class HttpsPlaybackPreparer(
    private val delegate: HlsPlaybackPreparer,
) : HlsPlaybackPreparer {
    override suspend fun prepare(
        data: UriMediaData,
        options: HlsPlaybackOptions,
        startPositionHintMillis: Long?,
    ): HlsPlaybackPreparerResult {
        val uri = upgradeToHttps(data.uri)
        val upgraded = if (uri == data.uri) data else UriMediaData(uri, data.headers, data.extraFiles, data.options)
        return delegate.prepare(upgraded, options, startPositionHintMillis)
    }
}
