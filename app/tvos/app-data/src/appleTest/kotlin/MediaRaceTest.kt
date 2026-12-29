/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */


package me.him188.ani.app.domain.media.selector

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import me.him188.ani.app.data.models.preference.MediaPreference
import me.him188.ani.app.data.models.preference.MediaSelectorSettings
import me.him188.ani.app.domain.media.fetch.MediaSourceFetchState
import me.him188.ani.app.domain.media.selector.MatchMetadata.EpisodeMatchKind
import me.him188.ani.app.domain.media.selector.MatchMetadata.SubjectMatchKind
import me.him188.ani.datasources.api.DefaultMedia
import me.him188.ani.datasources.api.EpisodeSort
import me.him188.ani.datasources.api.Media
import me.him188.ani.datasources.api.MediaProperties
import me.him188.ani.datasources.api.source.MediaSourceKind
import me.him188.ani.datasources.api.source.MediaSourceLocation
import me.him188.ani.app.domain.mediasource.codec.MediaSourceTier
import me.him188.ani.datasources.api.topic.EpisodeRange
import me.him188.ani.datasources.api.topic.FileSize
import me.him188.ani.datasources.api.topic.ResourceLocation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class MediaRaceTest {
    private val selected = MutableStateFlow<Media?>(null)
    private val attempts = mutableListOf<String>()
    private val playbacks = mutableListOf<Playback>()

    private class Playback(val id: String) : AutoCloseable {
        var isClosed = false
        override fun close() {
            isClosed = true
        }
    }

    /** @param delays 各个资源解析所需的毫秒数, 负数表示失败, 没有则永不完成 */
    private suspend fun TestScope.race(
        snapshots: MutableStateFlow<MediaAutoSelectSnapshot>,
        vararg delays: Pair<String, Long>,
        preferred: List<PreferredChannel> = emptyList(),
        includeOthers: Boolean = true,
        preferredFirst: Boolean = false,
        tiers: Map<String, Int> = emptyMap(),
    ): MediaRace.Result<Playback> = MediaRace(
        preferred, includeOthers, timeout = 15.seconds,
        MediaSelectorSourceTiers(tiers.mapValues { MediaSourceTier(it.value.toUInt()) }), preferredFirst,
    ) { media, _ ->
        attempts += media.mediaId
        val time = delays.toMap()[media.mediaId] ?: awaitCancellation()
        delay(if (time < 0) -time else time)
        if (time < 0) null else Playback(media.mediaId).also { playbacks += it }
    }.run(snapshots, selected)

    @Test
    fun `fastest source wins`() = runTest {
        val result = race(
            MutableStateFlow(snapshot(source("a", media("a1")), source("b", media("b1")), source("c", media("c1")))),
            "a1" to 3000, "b1" to 500,
        )
        assertEquals("b1", assertIs<MediaRace.Result.Won<Playback>>(result).candidate.result.mediaId)
        assertEquals(500, currentTime)
        assertEquals(setOf("a1", "b1", "c1"), attempts.toSet())
    }

    @Test
    fun `higher tier source wins when it is ready shortly after`() = runTest {
        val result = race(
            MutableStateFlow(snapshot(source("a", media("a1")), source("b", media("b1")), source("c", media("c1")))),
            "a1" to 500, "b1" to 900, "c1" to 1200,
            tiers = mapOf("a" to 2, "b" to 1, "c" to 0),
        )
        assertEquals("c1", assertIs<MediaRace.Result.Won<Playback>>(result).candidate.result.mediaId)
        assertEquals(1200, currentTime)
        assertEquals(setOf("a1", "b1"), playbacks.filter { it.isClosed }.map { it.id }.toSet())
    }

    @Test
    fun `slow higher tier source is only waited for a limited time`() = runTest {
        val result = race(
            MutableStateFlow(snapshot(source("a", media("a1")), source("b", media("b1")))),
            "a1" to 500, "b1" to 3000,
            tiers = mapOf("a" to 1, "b" to 0),
        )
        assertEquals("a1", assertIs<MediaRace.Result.Won<Playback>>(result).candidate.result.mediaId)
        assertEquals(1500, currentTime)
    }

    @Test
    fun `does not wait for lower tier sources`() = runTest {
        val result = race(
            MutableStateFlow(snapshot(source("a", media("a1")), source("b", media("b1")))),
            "a1" to 500, "b1" to 600,
            tiers = mapOf("a" to 0, "b" to 1),
        )
        assertEquals("a1", assertIs<MediaRace.Result.Won<Playback>>(result).candidate.result.mediaId)
        assertEquals(500, currentTime)
    }

    @Test
    fun `does not wait for pending sources`() = runTest {
        val result = race(
            MutableStateFlow(snapshot(source("a", state = MediaSourceFetchState.Working), source("b", media("b1")))),
            "b1" to 500,
        )
        assertEquals("b1", assertIs<MediaRace.Result.Won<Playback>>(result).candidate.result.mediaId)
    }

    @Test
    fun `tries media of one source in turn`() = runTest {
        val result = race(
            MutableStateFlow(snapshot(source("a", media("a1"), media("a2")))),
            "a1" to -100, "a2" to 200,
        )
        assertEquals("a2", assertIs<MediaRace.Result.Won<Playback>>(result).candidate.result.mediaId)
        assertEquals(listOf("a1", "a2"), attempts)
        assertEquals(300, currentTime)
    }

    @Test
    fun `ignores fuzzy matches and ends when nothing is available`() = runTest {
        val result = race(
            MutableStateFlow(
                snapshot(source("a", media("a1")), source("b", media("b1")), source("c"), fuzzy = setOf("b1")),
            ),
            "a1" to -100, "b1" to 1,
        )
        assertEquals(MediaRace.Result.NoneAvailable, result)
        assertEquals(listOf("a1"), attempts)
    }

    @Test
    fun `preferred source wins over faster ones`() = runTest {
        val result = race(
            MutableStateFlow(snapshot(source("a", media("a1"), media("a2")), source("b", media("b1")))),
            "a1" to 100, "a2" to 2000, "b1" to 100,
            preferred = listOf(preferred("a", "a2")),
        )
        assertEquals("a2", assertIs<MediaRace.Result.Won<Playback>>(result).candidate.result.mediaId)
    }

    @Test
    fun `falls back in order and then to the fastest`() = runTest {
        val snapshots = MutableStateFlow(
            snapshot(source("a", media("a1")), source("b", media("b1")), source("c", media("c1"))),
        )
        val order = listOf(preferred("a", "a1"), preferred("b", "b1"))
        val second = race(snapshots, "a1" to -500, "b1" to 1000, "c1" to 100, preferred = order)
        assertEquals("b1", assertIs<MediaRace.Result.Won<Playback>>(second).candidate.result.mediaId)
        val fastest = race(snapshots, "a1" to -500, "b1" to -1000, "c1" to 100, preferred = order)
        assertEquals("c1", assertIs<MediaRace.Result.Won<Playback>>(fastest).candidate.result.mediaId)
    }

    @Test
    fun `slow preferred source is only waited for a limited time`() = runTest {
        val result = race(
            MutableStateFlow(snapshot(source("a", media("a1")), source("b", media("b1")))),
            "b1" to 100,
            preferred = listOf(preferred("a", "a1", wait = 5.seconds)),
        )
        assertEquals("b1", assertIs<MediaRace.Result.Won<Playback>>(result).candidate.result.mediaId)
        assertEquals(5000, currentTime)
    }

    @Test
    fun `preferred source may use fuzzy matches`() = runTest {
        val result = race(
            MutableStateFlow(snapshot(source("a", media("a1")), source("b", media("b1")), fuzzy = setOf("a1"))),
            "a1" to 1000, "b1" to 100,
            preferred = listOf(preferred("a", "a1")),
        )
        assertEquals("a1", assertIs<MediaRace.Result.Won<Playback>>(result).candidate.result.mediaId)
    }

    @Test
    fun `only tries preferred sources when others are not included`() = runTest {
        val result = race(
            MutableStateFlow(snapshot(source("a", media("a1")), source("b", media("b1")))),
            "a1" to -100, "b1" to 100,
            preferred = listOf(preferred("a", "a1")), includeOthers = false,
        )
        assertEquals(MediaRace.Result.NoneAvailable, result)
        assertEquals(listOf("a1"), attempts)
    }

    @Test
    fun `preferred first does not try others when preferred is available`() = runTest {
        val result = race(
            MutableStateFlow(snapshot(source("a", media("a1")), source("b", media("b1")), source("c", media("c1")))),
            "a1" to 1000, "b1" to 100, "c1" to 100,
            preferred = listOf(preferred("a", "a1"), preferred("b", "b1")), preferredFirst = true,
        )
        assertEquals("a1", assertIs<MediaRace.Result.Won<Playback>>(result).candidate.result.mediaId)
        assertEquals(listOf("a1"), attempts)
    }

    @Test
    fun `preferred first tries others after preferred failed`() = runTest {
        val result = race(
            MutableStateFlow(snapshot(source("a", media("a1")), source("b", media("b1")), source("c", media("c1")))),
            "a1" to -1000, "b1" to 300, "c1" to 100,
            preferred = listOf(preferred("a", "a1")), preferredFirst = true,
        )
        assertEquals("c1", assertIs<MediaRace.Result.Won<Playback>>(result).candidate.result.mediaId)
        assertEquals(1100, currentTime)
    }

    @Test
    fun `preferred first gives up others after the timeout`() = runTest {
        val result = race(
            MutableStateFlow(snapshot(source("a", media("a1")), source("b", media("b1")))),
            "a1" to -1000,
            preferred = listOf(preferred("a", "a1")), preferredFirst = true,
        )
        assertEquals(MediaRace.Result.NoneAvailable, result)
        assertEquals(16000, currentTime)
    }

    @Test
    fun `gives up after the timeout`() = runTest {
        val result = race(MutableStateFlow(snapshot(source("a", media("a1")))))
        assertEquals(MediaRace.Result.NoneAvailable, result)
        assertEquals(15000, currentTime)
    }

    @Test
    fun `manual selection ends the race`() = runTest {
        selected.value = media("manual")
        val result = race(MutableStateFlow(snapshot(source("a", state = MediaSourceFetchState.Working))))
        assertEquals(MediaRace.Result.Preempted, result)
    }

    @Test
    fun `closes prepared playbacks that are not used`() = runTest {
        val result = race(
            MutableStateFlow(snapshot(source("a", media("a1")), source("b", media("b1")))),
            "a1" to 1000, "b1" to 100,
            preferred = listOf(preferred("a", "a1")),
        )
        assertEquals("a1", assertIs<MediaRace.Result.Won<Playback>>(result).playback.id)
        assertEquals(mapOf("a1" to false, "b1" to true), playbacks.associate { it.id to it.isClosed })
    }

    private fun preferred(sourceId: String, alliance: String, wait: Duration = 15.seconds) =
        PreferredChannel(SourceChannel(sourceId, alliance), wait)

    private class Source(val id: String, val state: MediaSourceFetchState, val media: List<Media>)

    private fun source(
        id: String, vararg media: Media, state: MediaSourceFetchState = MediaSourceFetchState.Succeed(0),
    ) = Source(id, state, media.toList())

    private fun snapshot(vararg sources: Source, fuzzy: Set<String> = emptySet()): MediaAutoSelectSnapshot {
        val snapshots = sources.map { MediaSourceSelectionSnapshot(it.id, MediaSourceKind.WEB, it.state, it.media) }
        val candidates = snapshots.flatMap { it.results }.map {
            val kind = if (it.mediaId in fuzzy) SubjectMatchKind.FUZZY else SubjectMatchKind.EXACT
            MaybeExcludedMedia.Included(it, MatchMetadata(kind, EpisodeMatchKind.EP, 100))
        }
        return MediaAutoSelectSnapshot(
            snapshots, candidates, candidates, MediaPreference.PlatformDefault, MediaSelectorSettings.Default,
            MediaSelectorContext.EmptyForPreview,
        )
    }

    /** ID 的首字母为数据源 */
    private fun media(id: String) = DefaultMedia(
        mediaId = id,
        mediaSourceId = id.take(1),
        originalUrl = "https://example.com/$id",
        download = ResourceLocation.WebVideo("https://example.com/$id"),
        originalTitle = id,
        publishedTime = 0,
        properties = MediaProperties(
            subjectName = null,
            episodeName = null,
            subtitleLanguageIds = listOf("CHS"),
            resolution = "1080P",
            alliance = id,
            size = FileSize.Unspecified,
            subtitleKind = null,
        ),
        episodeRange = EpisodeRange.single(EpisodeSort(1)),
        location = MediaSourceLocation.Online,
        kind = MediaSourceKind.WEB,
    )
}
