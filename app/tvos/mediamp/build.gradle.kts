/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

// mediamp 没有发布 tvOS 目标. 这里取它的 iOS 源码包, 为 tvOS 重新编译.
// 版本跟随 version catalog, 因此上游升级 mediamp 时无需改动此处.

plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("org.jetbrains.kotlin.plugin.compose")
}

val mediampSources = configurations.create("mediampSources") {
    isCanBeConsumed = false
    isTransitive = false
    attributes {
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.DOCUMENTATION))
        attribute(DocsType.DOCS_TYPE_ATTRIBUTE, objects.named(DocsType.SOURCES))
    }
}

val mediampModules = listOf("mediamp-internal-utils", "mediamp-api", "mediamp-source-ktxio", "mediamp-avkit")

dependencies {
    mediampModules.forEach {
        mediampSources("org.openani.mediamp:$it-iosarm64:${libs.versions.mediamp.get()}")
    }
}

/** 依赖 Compose UI 的文件. tvOS 界面用 SwiftUI 直接承载 AVPlayer, 不需要它们. */
val composeUiFiles = listOf(
    "**/compose/**",
    "**/rememberMediampPlayer.kt",
    "**/AVKitMediampPlayerSurface.kt",
    "**/AVKitMediampPlayerSurfaceProvider.kt",
)

val extractMediampSources = tasks.register<ExtractMediampSources>("extractMediampSources") {
    sourceJars.from(mediampSources)
    exclude(composeUiFiles)
    exclude("META-INF/**")
    duplicatesStrategy = DuplicatesStrategy.INCLUDE
    into(layout.buildDirectory.dir("mediamp-sources"))
}

kotlin {
    tvosArm64()
    tvosSimulatorArm64()

    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
        optIn.add("kotlinx.cinterop.ExperimentalForeignApi")
    }

    fun sources(sourceSet: String) = files(layout.buildDirectory.dir("mediamp-sources/$sourceSet")).builtBy(extractMediampSources)

    sourceSets.commonMain {
        kotlin.srcDir(sources("commonMain"))
        dependencies {
            api(libs.compose.runtime)
            api(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.io.core)
        }
    }
    sourceSets.nativeMain {
        kotlin.srcDir(sources("nativeMain"))
    }
    sourceSets.appleMain {
        kotlin.srcDir(sources("appleMain"))
        kotlin.srcDir(sources("iosMain"))
    }
}
