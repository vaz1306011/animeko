/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.tvos

import me.him188.ani.client.models.AniWatchTogetherMember
import me.him188.ani.client.models.AniWatchTogetherMemberState
import me.him188.ani.client.models.AniWatchTogetherWatchingInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class WatchTogetherStateTest {
    private val info = AniWatchTogetherWatchingInfo(
        subjectId = 1, episodeId = 2, subjectName = "subject", episodeSort = "03", episodeName = "",
        positionMillis = 10_000, positionAtMillis = 1_000, durationMillis = 100_000,
        paused = false, buffering = false, loading = false, playbackRate = 2f,
    )

    @Test
    fun `playback position advances only while playing`() {
        val playing = info.toTogetherPlayback(nowMillis = 6_000)
        assertEquals(TvTogetherPlaybackStatus.PLAYING, playing.status)
        assertEquals(20_000, playing.positionMillis)
        val paused = info.copy(paused = true).toTogetherPlayback(nowMillis = 6_000)
        assertEquals(TvTogetherPlaybackStatus.PAUSED, paused.status)
        assertEquals(10_000, paused.positionMillis)
        assertEquals(
            TvTogetherPlaybackStatus.LOADING,
            info.copy(paused = true, loading = true).toTogetherPlayback(6_000).status,
        )
    }

    @Test
    fun `member status`() {
        val member = AniWatchTogetherMember(
            userId = "a", nickname = "name", isHost = false, following = true,
            state = AniWatchTogetherMemberState.WATCHING, lastSeenAt = 0, watching = info,
        )
        assertEquals("观看中 · 第 03 话", member.toTogetherMember(0, selfUserId = null).status)
        assertEquals("观看中 · 第 03 话 · 自由观看", member.copy(following = false).toTogetherMember(0, null).status)
        val disconnected = member.copy(state = AniWatchTogetherMemberState.DISCONNECTED)
            .toTogetherMember(nowMillis = 150_000, selfUserId = "a")
        assertEquals("已掉线 · 2 分钟前", disconnected.status)
        assertTrue(disconnected.isDisconnected)
        assertTrue(disconnected.isSelf)
    }
}
