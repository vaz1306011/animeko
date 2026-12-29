/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.tvos

import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import me.him188.ani.app.data.models.danmaku.DanmakuQualityFilter
import me.him188.ani.app.data.models.danmaku.DanmakuRegexFilter
import me.him188.ani.app.data.repository.player.DanmakuRegexFilterRepository
import me.him188.ani.app.data.repository.user.SettingsRepository
import me.him188.ani.app.domain.danmaku.TraditionalDanmakuFilter
import me.him188.ani.danmaku.ui.DanmakuConfig
import me.him188.ani.danmaku.ui.DanmakuConfigRanges
import me.him188.ani.danmaku.ui.DanmakuStyle
import me.him188.ani.utils.coroutines.childScope
import kotlin.math.roundToInt
import kotlin.uuid.Uuid

/** 可以逐级调整的弹幕设置 */
enum class TvDanmakuProperty {
    FONT_SIZE, OPACITY, SPEED, DENSITY, DISPLAY_AREA, STROKE_WIDTH, FONT_WEIGHT,
}

/** 只有开和关的弹幕设置 */
enum class TvDanmakuOption {
    ENABLED, FLOATING, TOP, BOTTOM, COLOR, REGEX_FILTER, TRADITIONAL_FILTER,
}

/** 按 Animeko 服务器的评分筛选弹幕 */
enum class TvDanmakuQuality(internal val upstream: DanmakuQualityFilter) {
    ALL(DanmakuQualityFilter.ALL),

    /** 隐藏低分弹幕, 保留没有评分的弹幕 */
    STANDARD(DanmakuQualityFilter.STANDARD),

    /** 只显示高分弹幕 */
    HIGH_ONLY(DanmakuQualityFilter.HIGH_ONLY),
}

class TvDanmakuFilter(
    val id: String,
    val regex: String,
    val enabled: Boolean,
)

class TvDanmakuSettingsState internal constructor(
    val config: TvDanmakuConfig,
    private val upstreamConfig: DanmakuConfig,
    private val enabledOptions: Set<TvDanmakuOption>,
    val quality: TvDanmakuQuality,
    val filters: List<TvDanmakuFilter>,
) {
    fun isEnabled(option: TvDanmakuOption): Boolean = option in enabledOptions

    /** 密度为 `0..10` 的级别, 字重为 `100..900`, 其他为百分比 */
    fun value(property: TvDanmakuProperty): Int = with(upstreamConfig) {
        when (property) {
            TvDanmakuProperty.FONT_SIZE -> percent(style.fontSize.value / DanmakuStyle.Default.fontSize.value)
            TvDanmakuProperty.OPACITY -> percent(style.alpha)
            TvDanmakuProperty.SPEED -> percent(speed / DanmakuConfig.Default.speed)
            TvDanmakuProperty.DENSITY ->
                DanmakuConfigRanges.densityLevel(safeSeparation, densitySeparation).roundToInt()

            TvDanmakuProperty.DISPLAY_AREA -> percent(displayArea)
            TvDanmakuProperty.STROKE_WIDTH -> percent(style.strokeWidth / DanmakuStyle.Default.strokeWidth)
            TvDanmakuProperty.FONT_WEIGHT -> style.fontWeight.weight
        }
    }

    private fun percent(value: Float) = (value * 100).roundToInt()
}

/**
 * 读取和修改弹幕设置. 设置由所有账号共用, 播放中的弹幕会立即使用新的设置. 不再使用时必须 [close].
 *
 * 必须在主线程使用, 回调也在主线程执行. [close] 之前的修改总会保存.
 */
class TvDanmakuSettings(
    application: TvApplication,
    onUpdate: (TvDanmakuSettingsState) -> Unit,
) {
    private val settings = application.koin.get<SettingsRepository>()
    private val filters = application.koin.get<DanmakuRegexFilterRepository>()
    private val traditionalFilter = application.koin.get<TraditionalDanmakuFilter>()
    private val writeScope = application.scope
    private val scope: CoroutineScope = application.scope.childScope()

    init {
        scope.launch(Dispatchers.Main) {
            combine(
                settings.danmakuConfig.flow.distinctUntilChanged(),
                settings.danmakuEnabled.flow.distinctUntilChanged(),
                settings.danmakuFilterConfig.flow.distinctUntilChanged(),
                filters.flow,
                traditionalFilter.enabled,
            ) { config, enabled, filterConfig, filters, blockTraditional ->
                TvDanmakuSettingsState(
                    config = config.toTvConfig(),
                    upstreamConfig = config,
                    enabledOptions = buildSet {
                        if (enabled) add(TvDanmakuOption.ENABLED)
                        if (config.enableFloating) add(TvDanmakuOption.FLOATING)
                        if (config.enableTop) add(TvDanmakuOption.TOP)
                        if (config.enableBottom) add(TvDanmakuOption.BOTTOM)
                        if (config.enableColor) add(TvDanmakuOption.COLOR)
                        if (filterConfig.enableRegexFilter) add(TvDanmakuOption.REGEX_FILTER)
                        if (blockTraditional) add(TvDanmakuOption.TRADITIONAL_FILTER)
                    },
                    quality = TvDanmakuQuality.entries.first { it.upstream == filterConfig.qualityFilter },
                    filters = filters.map { TvDanmakuFilter(it.id, it.regex, it.enabled) },
                )
            }.collect { onUpdate(it) }
        }
    }

    /** 增加或减少一级, 到达范围的两端后不变. 每级的大小与 Android TV 版相同. */
    fun adjust(property: TvDanmakuProperty, increase: Boolean) = write {
        settings.danmakuConfig.update { adjust(property, if (increase) 1 else -1) }
    }

    fun setEnabled(option: TvDanmakuOption, enabled: Boolean) = write {
        when (option) {
            TvDanmakuOption.ENABLED -> settings.danmakuEnabled.set(enabled)
            TvDanmakuOption.FLOATING -> settings.danmakuConfig.update { copy(enableFloating = enabled) }
            TvDanmakuOption.TOP -> settings.danmakuConfig.update { copy(enableTop = enabled) }
            TvDanmakuOption.BOTTOM -> settings.danmakuConfig.update { copy(enableBottom = enabled) }
            TvDanmakuOption.COLOR -> settings.danmakuConfig.update { copy(enableColor = enabled) }
            TvDanmakuOption.REGEX_FILTER ->
                settings.danmakuFilterConfig.update { copy(enableRegexFilter = enabled) }

            TvDanmakuOption.TRADITIONAL_FILTER -> traditionalFilter.setEnabled(enabled)
        }
    }

    fun setQuality(quality: TvDanmakuQuality) = write {
        settings.danmakuFilterConfig.update { copy(qualityFilter = quality.upstream) }
    }

    /** 恢复默认的样式和显示的类型. 弹幕开关, 弹幕质量和屏蔽规则不变. */
    fun resetConfig() = write {
        settings.danmakuConfig.update { DanmakuConfig.Default.copy(textConversion = textConversion) }
    }

    fun isValidFilter(regex: String): Boolean = regex.isNotBlank() && runCatching { Regex(regex) }.isSuccess

    /** 屏蔽匹配正则表达式 [regex] 的弹幕. 普通文字会屏蔽包含它的弹幕. 必须先用 [isValidFilter] 检查. */
    fun addFilter(regex: String) = write {
        filters.add(DanmakuRegexFilter(Uuid.random().toString(), "", regex))
    }

    fun setFilterEnabled(filter: TvDanmakuFilter, enabled: Boolean) = write {
        filters.update(filter.id, DanmakuRegexFilter(filter.id, "", filter.regex, enabled))
    }

    fun removeFilter(filter: TvDanmakuFilter) = write {
        filters.remove(DanmakuRegexFilter(filter.id, "", filter.regex, filter.enabled))
    }

    fun close() = scope.cancel()

    private fun write(block: suspend () -> Unit) {
        writeScope.launch(Dispatchers.Main) { block() }
    }
}

private val densitySeparation = DanmakuConfigRanges.densitySeparation(desktop = false)

private fun DanmakuConfig.adjust(property: TvDanmakuProperty, step: Int): DanmakuConfig {
    val defaultStyle = DanmakuStyle.Default
    return when (property) {
        TvDanmakuProperty.FONT_SIZE -> {
            val scale = style.fontSize.value / defaultStyle.fontSize.value + step * 0.05f
            val fontSize = defaultStyle.fontSize.value * scale.coerceIn(DanmakuConfigRanges.FontSizeScale)
            copy(style = style.copy(fontSize = fontSize.sp))
        }

        TvDanmakuProperty.OPACITY ->
            copy(style = style.copy(alpha = (style.alpha + step * 0.05f).coerceIn(DanmakuConfigRanges.Opacity)))

        TvDanmakuProperty.SPEED -> {
            val scale = speed / DanmakuConfig.Default.speed + step * 0.1f
            copy(speed = DanmakuConfig.Default.speed * scale.coerceIn(DanmakuConfigRanges.SpeedScale))
        }

        TvDanmakuProperty.DENSITY -> {
            val level = DanmakuConfigRanges.densityLevel(safeSeparation, densitySeparation) + step
            copy(safeSeparation = DanmakuConfigRanges.separationForDensity(level, densitySeparation))
        }

        TvDanmakuProperty.DISPLAY_AREA ->
            copy(displayArea = (displayArea + step * 0.05f).coerceIn(DanmakuConfigRanges.DisplayArea))

        TvDanmakuProperty.STROKE_WIDTH -> {
            val scale = style.strokeWidth / defaultStyle.strokeWidth + step * 0.1f
            copy(
                style = style.copy(
                    strokeWidth = defaultStyle.strokeWidth * scale.coerceIn(DanmakuConfigRanges.StrokeWidthScale),
                ),
            )
        }

        TvDanmakuProperty.FONT_WEIGHT -> {
            val weight = (style.fontWeight.weight + step * 100).coerceIn(DanmakuConfigRanges.FontWeight)
            copy(style = style.copy(fontWeight = FontWeight(weight)))
        }
    }
}
