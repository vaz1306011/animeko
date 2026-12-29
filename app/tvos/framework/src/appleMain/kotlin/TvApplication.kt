/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package me.him188.ani.tvos

import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.files.SystemFileSystem
import me.him188.ani.app.data.network.AniApiProvider
import me.him188.ani.app.data.network.RemoteSubjectService
import me.him188.ani.app.data.network.SubjectService
import me.him188.ani.app.data.network.danmaku.AniDandanplayPoolSource
import me.him188.ani.app.data.persistent.dataStores
import me.him188.ani.app.data.persistent.database.AniDatabase
import me.him188.ani.app.data.repository.player.PlaybackHistorySyncer
import me.him188.ani.app.data.repository.user.SettingsRepository
import me.him188.ani.app.domain.danmaku.DanmakuRepository
import me.him188.ani.app.domain.danmaku.TraditionalDanmakuFilter
import me.him188.ani.app.domain.featureflag.FeatureFlag
import me.him188.ani.app.domain.featureflag.FeatureFlagManager
import me.him188.ani.app.domain.media.cache.storage.MediaSaveDirProvider
import me.him188.ani.app.domain.media.fetch.MediaSourceManager
import me.him188.ani.app.domain.media.hls.CachedVideoPlaybackPreparer
import me.him188.ani.app.domain.media.hls.HlsPlaybackPreparer
import me.him188.ani.app.domain.media.hls.HttpsPlaybackPreparer
import me.him188.ani.app.domain.media.hls.IFrameHlsPlaybackPreparer
import me.him188.ani.app.domain.media.hls.PlatformHlsPlaybackPreparer
import me.him188.ani.app.domain.media.hls.SlowReadMonitor
import me.him188.ani.app.domain.media.loudness.MediaLoudnessMeter
import me.him188.ani.app.domain.media.loudness.VolumeNormalizationSetting
import me.him188.ani.app.domain.media.resolver.ApiVideoMediaResolver
import me.him188.ani.app.domain.media.resolver.HttpStreamingMediaResolver
import me.him188.ani.app.domain.media.resolver.MediaResolver
import me.him188.ani.app.domain.media.resolver.PageSourceMediaResolver
import me.him188.ani.app.domain.media.resolver.PlaybackPreparation
import me.him188.ani.app.domain.media.selector.FastestMediaAutoSelectUseCase
import me.him188.ani.app.domain.media.selector.MediaSelectorAutoSelectUseCase
import me.him188.ani.app.domain.mediasource.web.captcha.CaptchaBrowserFactory
import me.him188.ani.app.domain.mediasource.web.captcha.ImageCaptchaRecognizer
import me.him188.ani.app.domain.mediasource.web.captcha.UnsupportedCaptchaBrowserFactory
import me.him188.ani.app.domain.mediasource.web.captcha.UnsupportedImageCaptchaRecognizer
import me.him188.ani.app.domain.settings.GetVideoScaffoldConfigUseCase
import me.him188.ani.app.platform.GrantedPermissionManager
import me.him188.ani.app.platform.IosContext
import me.him188.ani.app.platform.PermissionManager
import me.him188.ani.app.platform.createAppRootCoroutineScope
import me.him188.ani.app.platform.getCommonKoinModule
import me.him188.ani.app.platform.startCommonKoinModule
import me.him188.ani.danmaku.dandanplay.DandanplayPoolSource
import me.him188.ani.datasources.api.source.MediaSourceKind
import me.him188.ani.utils.io.SystemCacheDir
import me.him188.ani.utils.io.absolutePath
import me.him188.ani.utils.io.createDirectories
import me.him188.ani.utils.io.resolve
import me.him188.ani.utils.logging.IosLoggingConfigurator
import org.koin.core.Koin
import org.koin.core.context.startKoin
import org.koin.core.context.stopKoin
import org.koin.dsl.module

/**
 * 一个账号的 App 服务. 同一时间只能有一个, 见 [startTvApplication].
 *
 * 切换账号会停止当前的服务并创建新的 [TvApplication], 见 [TvAccountSwitcher].
 */
class TvApplication internal constructor(
    val koin: Koin,
    val scope: CoroutineScope,
    val accountId: String,
    internal val storage: TvAccountStorage,
) {
    val accounts: List<TvSavedAccount> get() = storage.accounts

    /** 是否已经有在线数据源, 并且最近没有变化. 更新订阅时会连续变化多次. */
    @OptIn(ExperimentalCoroutinesApi::class)
    internal val isMediaSourcesReady: StateFlow<Boolean> = koin.get<MediaSourceManager>().allInstances
        .transformLatest { instances ->
            emit(false)
            if (instances.any { it.source.kind == MediaSourceKind.WEB }) {
                delay(500.milliseconds)
                emit(true)
            }
        }
        .stateIn(scope, SharingStarted.Eagerly, false)

    /** 从服务器取得其他设备的观看进度, 并上传本机的. App 回到前台时调用. 没有登录时不做任何事. */
    fun syncPlayHistory() = koin.get<PlaybackHistorySyncer>().requestSync()

    /** 停止所有服务. 之后不能再使用此实例. */
    internal suspend fun stop() {
        // 上游的部分服务使用自己的 CoroutineScope, 停止后仍可能读取数据库, 因此不关闭数据库
        withTimeoutOrNull(5.seconds) { scope.coroutineContext.job.cancelAndJoin() }
        stopKoin()
    }
}

/**
 * 使用上次的账号启动数据库, 设置, 网络和登录等服务. 必须在使用其他服务前调用, 整个进程只能调用一次.
 *
 * tvOS 不允许 App 写入 Application Support, 只能写入 Caches, 因此所有数据都保存在 Caches 中.
 * 系统空间不足时可能会在 App 未运行时清除这些数据, 包括登录状态.
 */
fun startTvApplication(): TvApplication {
    val storage = TvAccountStorage(
        cacheDir = SystemCacheDir.resolve("cache").apply { createDirectories() },
        dataDir = SystemCacheDir.resolve("data").apply { createDirectories() },
    )
    val deviceContext = storage.deviceContext
    IosLoggingConfigurator.configure(deviceContext.files.logsDir.path, SystemFileSystem)
    storage.deleteRemovedAccounts()
    return startTvApplication(storage)
}

/** 启动 [TvAccountStorage.currentAccountId] 的服务. */
internal fun startTvApplication(storage: TvAccountStorage): TvApplication {
    val scope = createAppRootCoroutineScope()
    val deviceContext = storage.deviceContext
    val accountId = storage.currentAccountId
    val accountContext = storage.createAccountContext(accountId)
    // Context.dataStores 是进程内唯一的实例, 由首次访问的 Context 决定位置. 先访问一次, 使它保存在共用目录.
    val sharedStores = deviceContext.dataStores
    check(accountContext.dataStores === sharedStores) { "Context.dataStores must be shared by all accounts" }

    val koin = startKoin {
        modules(getCommonKoinModule({ accountContext }, scope, enableMediaCache = false))
        modules(getTvosModules(deviceContext, scope))
        modules(accountModule(storage, accountId))
    }.startCommonKoinModule(accountContext, scope).koin
    storage.openedDatabases[accountId] = koin.get()

    scope.launch {
        // 没有 BT 引擎, 自动选源必须优先在线源
        koin.get<SettingsRepository>().mediaSelectorSettings.update {
            if (preferKind == MediaSourceKind.WEB) this else copy(preferKind = MediaSourceKind.WEB)
        }
    }
    return TvApplication(koin, scope, accountId, storage)
}

/** 上游在服务器没有配置此开关时关闭. tvOS 版默认启用, 因此没有弹弹play 密钥也能取得弹弹play 弹幕. */
private fun FeatureFlagManager.isDanmakuServerPoolEnabled(): Boolean =
    config(FeatureFlag.DANMAKU_SERVER_POOL).boolean("enabled", true)

private fun getTvosModules(context: IosContext, scope: CoroutineScope) = module {
    single { TvSubjectService(RemoteSubjectService(get<AniApiProvider>().subjectApi, sessionManager = get())) }
    single<SubjectService> { get<TvSubjectService>() }
    single<PermissionManager> { GrantedPermissionManager }
    single<CaptchaBrowserFactory> { UnsupportedCaptchaBrowserFactory }
    single<ImageCaptchaRecognizer> { UnsupportedImageCaptchaRecognizer }
    single<GetVideoScaffoldConfigUseCase> {
        val settings = get<SettingsRepository>()
        // 上游的 PlayerSession 只在 autoSkipOpEd 或过滤广告时使用 HlsPlaybackPreparer, 而进度条预览和视频缓存总是需要它.
        // 是否自动跳过由 TvOpEdSkipper 直接读取设置决定, 不受影响.
        GetVideoScaffoldConfigUseCase { settings.videoScaffoldConfig.flow.map { it.copy(autoSkipOpEd = true) } }
    }
    single<MediaSaveDirProvider> {
        object : MediaSaveDirProvider {
            override val saveDir: String get() = context.files.defaultMediaCacheBaseDir.absolutePath
        }
    }
    single<DandanplayPoolSource> {
        AniDandanplayPoolSource(get<AniApiProvider>().danmakuApi, get<FeatureFlagManager>()::isDanmakuServerPoolEnabled)
    }
    single<DanmakuRepository> {
        DanmakuRepository(
            parentCoroutineContext = scope.coroutineContext,
            danmakuApi = get<AniApiProvider>().danmakuApi,
            danmakuDao = get<AniDatabase>().danmakuDao(),
            httpClientProvider = get(),
            getMediaCacheUseCase = get(),
            getSubjectEpisodeInfoBundleFlowUseCase = get(),
            settingsRepository = get(),
            serverPoolEnabled = get<FeatureFlagManager>()::isDanmakuServerPoolEnabled,
        )
    }
    single { SlowReadMonitor() }
    single {
        PlaybackPreparation(
            resolverDelegate = MediaResolver.from(
                listOf(
                    HttpStreamingMediaResolver(),
                    ApiVideoMediaResolver(get<MediaSourceManager>().apiVideoResolverLoader),
                    PageSourceMediaResolver(get<MediaSourceManager>().webVideoMatcherLoader, get()),
                ),
            ),
            preparerDelegate = HttpsPlaybackPreparer(
                CachedVideoPlaybackPreparer(
                    IFrameHlsPlaybackPreparer(PlatformHlsPlaybackPreparer(get()), get()), get(), get(),
                ),
            ),
            httpClientProvider = get(),
            getConfig = get(),
            getSourceInstances = get(),
        )
    }
    single { VolumeNormalizationSetting(context.dataStores.preferencesStore) }
    single { MediaLoudnessMeter(get()) }
    single { TraditionalDanmakuFilter(context.dataStores.preferencesStore) }
    single<MediaResolver> { get<PlaybackPreparation>().resolver }
    single<HlsPlaybackPreparer> { get<PlaybackPreparation>().preparer }
    single {
        FastestMediaAutoSelectUseCase(
            manualSources = get(),
            preparation = get(),
            playHistory = get(),
            getSettings = get(),
            getSourceTiers = get(),
        )
    }
    single<MediaSelectorAutoSelectUseCase> { get<FastestMediaAutoSelectUseCase>() }
}
