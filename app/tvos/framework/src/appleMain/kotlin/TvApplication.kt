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
import kotlinx.coroutines.launch
import kotlinx.io.files.SystemFileSystem
import me.him188.ani.app.data.persistent.dataStores
import me.him188.ani.app.data.repository.player.PlaybackHistorySyncer
import me.him188.ani.app.data.repository.user.SettingsRepository
import me.him188.ani.app.domain.media.cache.storage.MediaSaveDirProvider
import me.him188.ani.app.domain.media.fetch.MediaSourceManager
import me.him188.ani.app.domain.media.hls.HlsPlaybackPreparer
import me.him188.ani.app.domain.media.hls.PlatformHlsPlaybackPreparer
import me.him188.ani.app.domain.media.resolver.ApiVideoMediaResolver
import me.him188.ani.app.domain.media.resolver.HttpStreamingMediaResolver
import me.him188.ani.app.domain.media.resolver.MediaResolver
import me.him188.ani.app.domain.media.resolver.PageSourceMediaResolver
import me.him188.ani.app.domain.mediasource.web.captcha.CaptchaBrowserFactory
import me.him188.ani.app.domain.mediasource.web.captcha.ImageCaptchaRecognizer
import me.him188.ani.app.domain.mediasource.web.captcha.UnsupportedCaptchaBrowserFactory
import me.him188.ani.app.domain.mediasource.web.captcha.UnsupportedImageCaptchaRecognizer
import me.him188.ani.app.platform.GrantedPermissionManager
import me.him188.ani.app.platform.IosContext
import me.him188.ani.app.platform.PermissionManager
import me.him188.ani.app.platform.createAppRootCoroutineScope
import me.him188.ani.app.platform.getCommonKoinModule
import me.him188.ani.app.platform.startCommonKoinModule
import me.him188.ani.datasources.api.source.MediaSourceKind
import me.him188.ani.utils.io.SystemCacheDir
import me.him188.ani.utils.io.absolutePath
import me.him188.ani.utils.io.createDirectories
import me.him188.ani.utils.io.resolve
import me.him188.ani.utils.logging.IosLoggingConfigurator
import org.koin.core.Koin
import org.koin.core.context.startKoin
import org.koin.dsl.module

/** 启动后的 App 服务. 整个进程只应创建一个, 见 [startTvApplication]. */
class TvApplication internal constructor(
    val koin: Koin,
    val scope: CoroutineScope,
) {
    /** 从服务器取得其他设备的观看进度, 并上传本机的. App 回到前台时调用. 没有登录时不做任何事. */
    fun syncPlayHistory() = koin.get<PlaybackHistorySyncer>().requestSync()
}

/**
 * 使用上次的账号启动数据库, 设置, 网络和登录等服务. 必须在使用其他服务前调用一次.
 *
 * tvOS 不允许 App 写入 Application Support, 只能写入 Caches, 因此所有数据都保存在 Caches 中.
 * 系统空间不足时可能会在 App 未运行时清除这些数据, 包括登录状态.
 */
fun startTvApplication(): TvApplication {
    val scope = createAppRootCoroutineScope()
    val storage = TvAccountStorage(
        cacheDir = SystemCacheDir.resolve("cache").apply { createDirectories() },
        dataDir = SystemCacheDir.resolve("data").apply { createDirectories() },
    )
    val deviceContext = storage.deviceContext
    IosLoggingConfigurator.configure(deviceContext.files.logsDir.path, SystemFileSystem)

    val accountContext = storage.createAccountContext(storage.currentAccountId)
    // Context.dataStores 是进程内唯一的实例, 由首次访问的 Context 决定位置. 先访问一次, 使它保存在共用目录.
    val sharedStores = deviceContext.dataStores
    check(accountContext.dataStores === sharedStores) { "Context.dataStores must be shared by all accounts" }

    val koin = startKoin {
        modules(getCommonKoinModule({ accountContext }, scope, enableMediaCache = false))
        modules(getTvosModules(deviceContext))
        modules(accountModule(accountContext))
    }.startCommonKoinModule(accountContext, scope).koin

    scope.launch {
        // 没有 BT 引擎, 自动选源必须优先在线源
        koin.get<SettingsRepository>().mediaSelectorSettings.update {
            if (preferKind == MediaSourceKind.WEB) this else copy(preferKind = MediaSourceKind.WEB)
        }
    }
    return TvApplication(koin, scope)
}

private fun getTvosModules(context: IosContext) = module {
    single<PermissionManager> { GrantedPermissionManager }
    single<CaptchaBrowserFactory> { UnsupportedCaptchaBrowserFactory }
    single<ImageCaptchaRecognizer> { UnsupportedImageCaptchaRecognizer }
    single<HlsPlaybackPreparer> { PlatformHlsPlaybackPreparer(get()) }
    single<MediaSaveDirProvider> {
        object : MediaSaveDirProvider {
            override val saveDir: String get() = context.files.defaultMediaCacheBaseDir.absolutePath
        }
    }
    factory<MediaResolver> {
        MediaResolver.from(
            listOf(
                HttpStreamingMediaResolver(),
                ApiVideoMediaResolver(get<MediaSourceManager>().apiVideoResolverLoader),
                PageSourceMediaResolver(get<MediaSourceManager>().webVideoMatcherLoader, get()),
            ),
        )
    }
}
