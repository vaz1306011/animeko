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
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.daysUntil
import kotlinx.datetime.number
import kotlinx.datetime.toLocalDateTime
import me.him188.ani.app.data.models.subject.displayName
import me.him188.ani.app.domain.episode.AiringScheduleForDate
import me.him188.ani.app.domain.episode.EpisodeWithAiringTime
import me.him188.ani.app.domain.episode.GetAnimeScheduleFlowUseCase
import me.him188.ani.utils.coroutines.childScope
import kotlin.time.Clock

class TvScheduleItem(
    val subject: TvSubject,
    val episodeId: Int,
    /** 例如 `03` */
    val episodeSort: String,
    val episodeName: String,
    /** 例如 `23:30`. 时间未定时为 `null` */
    val time: String?,
)

class TvScheduleDay(
    /** 与今天相差的天数 */
    val offset: Int,
    val month: Int,
    val day: Int,
    /** `1..7`, 星期一为 1 */
    val weekday: Int,
    /** 按放送时间排序, 时间未定的在最后 */
    val items: List<TvScheduleItem>,
)

/**
 * 加载前后一周的新番时间表. 不再使用时必须 [close]. 必须在主线程使用, 回调也在主线程执行.
 *
 * @param onUpdate 加载失败时 `days` 为 `null`
 */
class TvScheduleLoader(
    application: TvApplication,
    private val onUpdate: (days: List<TvScheduleDay>?, error: TvLoadError?) -> Unit,
) {
    private val getSchedule = application.koin.get<GetAnimeScheduleFlowUseCase>()
    private val scope: CoroutineScope = application.scope.childScope()
    private var job: Job? = null
    private var loadedDate: LocalDate? = null

    /** 加载今天的时间表. 今天的已经加载时不做任何事, 并返回 `false`. */
    fun load(): Boolean {
        val timeZone = TimeZone.currentSystemDefault()
        val today = Clock.System.now().toLocalDateTime(timeZone).date
        if (loadedDate == today) return false
        loadedDate = today
        job?.cancel()
        job = scope.launch(Dispatchers.Main) {
            try {
                getSchedule(today, timeZone).collect { days ->
                    onUpdate(days.map { it.toTvDay(today, timeZone) }, null)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                loadedDate = null
                onUpdate(null, TvLoadError.from(e))
            }
        }
        return true
    }

    /** 重新加载今天的时间表. */
    fun refresh() {
        loadedDate = null
        load()
    }

    fun close() = scope.cancel()

    private fun AiringScheduleForDate.toTvDay(today: LocalDate, timeZone: TimeZone) = TvScheduleDay(
        offset = today.daysUntil(date),
        month = date.month.number,
        day = date.day,
        weekday = date.dayOfWeek.ordinal + 1,
        items = list
            .sortedWith(compareByDescending<EpisodeWithAiringTime> { it.timeKnown }.thenBy { it.airingTime })
            .map { it.toTvItem(timeZone) },
    )

    private fun EpisodeWithAiringTime.toTvItem(timeZone: TimeZone): TvScheduleItem {
        val time = airingTime.toLocalDateTime(timeZone).time
        return TvScheduleItem(
            subject = TvSubject(subject.subjectId, subject.displayName, subject.imageLarge),
            episodeId = episode.episodeId,
            episodeSort = episode.sort.toString(),
            episodeName = episode.displayName,
            time = if (timeKnown) {
                "${time.hour.toString().padStart(2, '0')}:${time.minute.toString().padStart(2, '0')}"
            } else {
                null
            },
        )
    }
}
