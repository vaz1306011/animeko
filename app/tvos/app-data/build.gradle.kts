/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

// 上游的业务逻辑: 数据库, 设置, 登录, 选源, 弹幕加载等.

plugins {
    id("ani.tvos-upstream")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

compileUpstreamModules(
    "app/shared/app-platform",
    "app/shared/video-player/api",
    "app/shared/video-player/torrent-source",
    "app/shared/app-data",
    "danmaku/ui-config",
    "utils/http-downloader",
    "torrent/pikpak",
)

// 回到前台时恢复本机服务
patchUpstreamFile(
    sourceSet = "appleMain",
    path = "app/shared/app-data/src/appleMain/kotlin/domain/media/hls/HlsProxyServer.apple.kt",
    original = "HlsProxyServerFactory get() = KtorNetworkHlsProxyServer.Factory\n",
    replacement = "HlsProxyServerFactory get() = ForegroundRestoringHlsProxyServerFactory\n",
)

// 用多个连接下载 HLS 的分片
patchUpstreamFile(
    sourceSet = "commonMain",
    path = "app/shared/app-data/src/commonMain/kotlin/domain/media/hls/PlatformHlsPlaybackPreparer.kt",
    original = "maxRequestsPerHost = SESSION_MAX_REQUESTS_PER_HOST),\n",
    replacement = "maxRequestsPerHost = SESSION_MAX_REQUESTS_PER_HOST)\n" +
            "                .withParallelDownloads(httpClientProvider),\n",
)

val generateBuildConfig = tasks.register<GenerateBuildConfig>("generateBuildConfig") {
    versionName = upstreamProperty("version.name").orElse("0.0.0")
    fields.put("dandanplayAppId", upstreamProperty("ani.dandanplay.app.id").orElse(""))
    fields.put("dandanplayAppSecret", upstreamProperty("ani.dandanplay.app.secret").orElse(""))
    fields.put("sentryDsn", "")
    fields.put("overrideAniApiServer", upstreamProperty("ani.api.server").orElse(""))
    fields.put("distroChannel", "default")
    outputDirectory = layout.buildDirectory.dir("generated/buildconfig")
}

kotlin {
    compilerOptions {
        optIn.add("androidx.paging.ExperimentalPagingApi")
    }

    sourceSets.commonMain {
        kotlin.exclude(
            // Compose 界面
            "**/captcha/InteractiveSolveDialog.kt",
        )
        dependencies {
            api(project(":core"))
            api(project(":compose-stubs"))
            api(project(":third-party"))
            api(libs.androidx.room.runtime)
            api(libs.sqlite.bundled)
            api(libs.paging.common)
            api(libs.datastore.core)
            api(libs.datastore.preferences.core)
            api(libs.koin.core)
            api(libs.compose.lifecycle.viewmodel)
            api(libs.compose.lifecycle.runtime)
            api(libs.compose.navigation3.runtime)
            implementation(libs.kotlinx.serialization.json.io)
            implementation(libs.ktor.network)
        }
    }
    sourceSets.commonTest.dependencies {
        implementation(kotlin("test"))
        implementation(libs.kotlinx.coroutines.test)
    }
    sourceSets.nativeMain.dependencies {
        implementation(libs.kotlinx.io.okio)
    }
    sourceSets.appleMain {
        kotlin.srcDir(generateBuildConfig)
        kotlin.exclude(
            // tvOS 没有 WebKit
            "**/resolver/MediaResolver.apple.kt",
            "**/resolver/WebViewVideoExtractor.ios.kt",
            // 依赖 iOS 界面和屏幕亮度
            "**/platform/AniHostingUIViewController.kt",
            "**/platform/SwiftBridge.kt",
            "**/platform/ViewControllerProperties.kt",
            "**/platform/features/PlatformComponentAccessors.ios.kt",
            "**/navigation/IosBrowserNavigator.kt",
        )
    }
}

ksp {
    // 读取上游的 schema 以生成自动迁移, 但不写入上游目录
    arg("room.internal.schemaInput", upstreamRoot.resolve("app/shared/app-data/schemas").canonicalPath)
    arg("room.internal.schemaOutput", layout.buildDirectory.dir("room-schemas").get().asFile.path)
}

dependencies {
    add("kspTvosArm64", libs.androidx.room.compiler)
    add("kspTvosSimulatorArm64", libs.androidx.room.compiler)
}
