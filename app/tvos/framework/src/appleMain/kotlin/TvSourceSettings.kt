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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import me.him188.ani.app.data.models.preference.MediaPreference
import me.him188.ani.app.data.models.preference.MediaSelectorSettings
import me.him188.ani.app.data.repository.media.MediaSourceSubscriptionRepository
import me.him188.ani.app.data.repository.user.SettingsRepository
import me.him188.ani.app.domain.media.fetch.MediaSourceManager
import me.him188.ani.app.domain.mediasource.subscription.MediaSourceSubscription
import me.him188.ani.app.domain.mediasource.subscription.MediaSourceSubscriptionUpdater
import me.him188.ani.app.domain.mediasource.subscription.displayName
import me.him188.ani.datasources.api.source.MediaSourceKind
import me.him188.ani.datasources.api.topic.Resolution
import me.him188.ani.datasources.api.topic.SubtitleLanguage
import me.him188.ani.utils.coroutines.childScope
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/** 一个在线数据源 */
class TvSource internal constructor(
    val id: String,
    val name: String,
    /** 没有介绍时为空 */
    val summary: String,
    val enabled: Boolean,
)

/** 提供一组数据源的订阅 */
class TvSourceSubscription internal constructor(
    val id: String,
    val name: String,
    val url: String,
    val enabled: Boolean,
    /** 其中可以在 tvOS 使用的数据源数量, 不包含 BT 数据源 */
    val sourceCount: Int,
    /** 最近一次更新是否失败 */
    val hasError: Boolean,
)

/** 按优先顺序选择的偏好 */
enum class TvSourcePreference { SUBTITLE_LANGUAGE, RESOLUTION }

class TvPreferenceChoice internal constructor(
    val id: String,
    val name: String,
)

/** 只有开和关的选源设置 */
enum class TvSourceOption {
    /** 有合适的资源时立即播放, 不等待所有数据源查询完成. 使用最先可以播放的资源 */
    FAST_SELECT,

    /** 也使用没有识别到字幕的资源 */
    ALLOW_NO_SUBTITLE,

    /** 再次播放同一部番剧时, 使用上次手动选择的数据源, 即使它已停用 */
    ENABLE_LAST_SELECTED,
}

class TvSourceSettingsState internal constructor(
    val sources: List<TvSource>,
    val subscriptions: List<TvSourceSubscription>,
    val isUpdating: Boolean,
    /** 切换剧集时, 只等待上一集数据源的秒数. -1 表示一直等待 */
    val waitSeconds: Int,
    private val enabledOptions: Set<TvSourceOption>,
    private val preferences: Map<TvSourcePreference, List<TvPreferenceChoice>?>,
) {
    fun isEnabled(option: TvSourceOption): Boolean = option in enabledOptions

    /** 选择的偏好, 优先的在前. `null` 表示任意. */
    fun selected(preference: TvSourcePreference): List<TvPreferenceChoice>? = preferences[preference]
}

/**
 * 读取和修改数据源, 订阅和自动选源的设置. 设置由所有账号共用. 不再使用时必须 [close].
 *
 * 必须在主线程使用, 回调也在主线程执行. [close] 之前的修改总会保存.
 */
class TvSourceSettings(
    application: TvApplication,
    onUpdate: (TvSourceSettingsState) -> Unit,
) {
    private val settings = application.koin.get<SettingsRepository>()
    private val sourceManager = application.koin.get<MediaSourceManager>()
    private val subscriptions = application.koin.get<MediaSourceSubscriptionRepository>()
    private val updater = application.koin.get<MediaSourceSubscriptionUpdater>()
    private val writeScope = application.scope
    private val scope: CoroutineScope = application.scope.childScope()
    private val runningUpdates = MutableStateFlow(0)

    /** 单位为秒, -1 表示一直等待 */
    val waitOptions: List<Int> = listOf(3, 5, 8, 10, 15, -1)

    init {
        scope.launch(Dispatchers.Main) {
            combine(
                sourceManager.allInstances,
                subscriptions.flow,
                settings.mediaSelectorSettings.flow,
                settings.defaultMediaPreference.flow,
                runningUpdates,
            ) { instances, subscriptions, selector, preference, runningUpdates ->
                // tvOS 不支持 BT, 也没有本地缓存
                val online = instances.filter {
                    !sourceManager.isLocal(it.factoryId) && it.source.kind == MediaSourceKind.WEB
                }
                TvSourceSettingsState(
                    sources = online.map {
                        TvSource(
                            it.instanceId, it.source.info.displayName, it.source.info.description.orEmpty(), it.isEnabled,
                        )
                    },
                    subscriptions = subscriptions.map { subscription ->
                        TvSourceSubscription(
                            id = subscription.subscriptionId,
                            name = subscription.displayName,
                            url = subscription.url,
                            enabled = subscription.enabled,
                            sourceCount = online.count { it.config.subscriptionId == subscription.subscriptionId },
                            hasError = subscription.lastUpdated?.error != null,
                        )
                    },
                    isUpdating = runningUpdates > 0,
                    waitSeconds = selector.fastSelectWebLowTierToleranceDuration.let {
                        if (it.isInfinite()) -1 else it.inWholeSeconds.toInt().coerceAtLeast(waitOptions.first())
                    },
                    enabledOptions = buildSet {
                        if (selector.fastSelectWebKind) add(TvSourceOption.FAST_SELECT)
                        if (preference.showWithoutSubtitle) add(TvSourceOption.ALLOW_NO_SUBTITLE)
                        if (selector.autoEnableLastSelected) add(TvSourceOption.ENABLE_LAST_SELECTED)
                    },
                    preferences = TvSourcePreference.entries.associateWith { type ->
                        val choices = choices(type)
                        preference.selectedIds(type)?.map { id ->
                            choices.find { it.id == id } ?: TvPreferenceChoice(id, id)
                        }
                    },
                )
            }.collect { onUpdate(it) }
        }
    }

    fun choices(preference: TvSourcePreference): List<TvPreferenceChoice> = when (preference) {
        TvSourcePreference.SUBTITLE_LANGUAGE ->
            SubtitleLanguage.matchableEntries.map { TvPreferenceChoice(it.id, it.displayName) }

        TvSourcePreference.RESOLUTION ->
            Resolution.entries.sortedDescending().map { TvPreferenceChoice(it.id, it.displayName) }
    }

    /** @param ids 按优先顺序排列. `null` 表示任意 */
    fun setPreference(preference: TvSourcePreference, ids: List<String>?) = updatePreference {
        when (preference) {
            TvSourcePreference.SUBTITLE_LANGUAGE -> copy(fallbackSubtitleLanguageIds = ids)
            TvSourcePreference.RESOLUTION -> copy(fallbackResolutions = ids)
        }
    }

    fun setEnabled(option: TvSourceOption, enabled: Boolean) = when (option) {
        TvSourceOption.FAST_SELECT -> updateSelector { copy(fastSelectWebKind = enabled) }
        TvSourceOption.ALLOW_NO_SUBTITLE -> updatePreference { copy(showWithoutSubtitle = enabled) }
        TvSourceOption.ENABLE_LAST_SELECTED -> updateSelector { copy(autoEnableLastSelected = enabled) }
    }

    /** @param seconds [waitOptions] 之一 */
    fun setWaitSeconds(seconds: Int) = updateSelector {
        copy(fastSelectWebLowTierToleranceDuration = if (seconds < 0) Duration.INFINITE else seconds.seconds)
    }

    fun setSourceEnabled(source: TvSource, enabled: Boolean) = write { sourceManager.setEnabled(source.id, enabled) }

    /** 同时启用或停用其中的所有数据源. */
    fun setSubscriptionEnabled(subscription: TvSourceSubscription, enabled: Boolean) = write {
        subscriptions.update(subscription.id) { current ->
            sourceManager.setEnabled(
                sourceManager.getListBySubscriptionId(subscription.id).map { it.instanceId }, enabled,
            )
            current.copy(enabled = enabled)
        }
    }

    fun isValidSubscriptionUrl(url: String): Boolean =
        Regex("""https?://[^\s/]+\S*""", RegexOption.IGNORE_CASE).matches(url.trim())

    /** 添加订阅并下载其中的数据源. 已经有相同地址的订阅时只更新它. */
    fun addSubscription(url: String) {
        if (!isValidSubscriptionUrl(url)) return
        write {
            val existing = subscriptions.flow.first().find { it.url == url.trim() }
            val id = existing?.subscriptionId ?: Uuid.random().toString().also {
                subscriptions.add(MediaSourceSubscription(subscriptionId = it, url = url.trim()))
            }
            launchUpdate { updater.update(id) }
        }
    }

    /** 同时删除其中的所有数据源. */
    fun removeSubscription(subscription: TvSourceSubscription) = write {
        sourceManager.removeInstances(sourceManager.getListBySubscriptionId(subscription.id).map { it.instanceId })
        subscriptions.flow.first().find { it.subscriptionId == subscription.id }?.let { subscriptions.remove(it) }
    }

    /** 重新下载所有启用的订阅. */
    fun updateSubscriptions() = launchUpdate { updater.updateAllOutdated(force = true) }

    fun close() = scope.cancel()

    /** 下载可能需要较长时间, 因此不占用 [writeLock]. */
    private fun launchUpdate(block: suspend () -> Unit) {
        runningUpdates.update { it + 1 }
        writeScope.launch(Dispatchers.Main) {
            try {
                block()
            } finally {
                runningUpdates.update { it - 1 }
            }
        }
    }

    private fun updateSelector(block: MediaSelectorSettings.() -> MediaSelectorSettings) =
        write { settings.mediaSelectorSettings.update(block) }

    private fun updatePreference(block: MediaPreference.() -> MediaPreference) =
        write { settings.defaultMediaPreference.update(block) }

    private fun write(block: suspend () -> Unit) {
        // 上游的 Settings.update 先读后写, 连续按键时需要逐个执行
        writeScope.launch(Dispatchers.Main) { writeLock.withLock { block() } }
    }

    private companion object {
        val writeLock = Mutex()
    }
}

private fun MediaPreference.selectedIds(preference: TvSourcePreference): List<String>? = when (preference) {
    TvSourcePreference.SUBTITLE_LANGUAGE -> fallbackSubtitleLanguageIds
    TvSourcePreference.RESOLUTION -> fallbackResolutions
}
