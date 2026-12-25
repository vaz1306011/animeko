/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

// app-data 使用的, 没有发布 tvOS 目标的第三方库. 取它们的 iOS 源码包, 为 tvOS 重新编译.
// 除 pikpak-kotlin 的版本需要与 torrent/pikpak 保持一致外, 版本都跟随 version catalog.

plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("org.jetbrains.kotlin.plugin.serialization")
}

val librarySources = configurations.create("librarySources") {
    isCanBeConsumed = false
    isTransitive = false
    attributes {
        attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.DOCUMENTATION))
        attribute(DocsType.DOCS_TYPE_ATTRIBUTE, objects.named(DocsType.SOURCES))
    }
}

val pikpakVersion = "2.0.0"

dependencies {
    librarySources("androidx.room:room-paging-iosarm64:${libs.versions.room.get()}")
    librarySources("org.openani.mediamp:mediamp-ffmpeg-iosarm64:${libs.versions.mediamp.get()}")
    librarySources("io.github.nihildigit:pikpak-kotlin-iosarm64:$pikpakVersion")
    val sokkuriVersion = libs.sokkuri.runtime.get().version
    listOf("api", "engine", "config", "resource", "runtime").forEach {
        librarySources("com.generalk1ng.sokkuri:sokkuri-$it-iosarm64:$sokkuriVersion")
    }
}

val extractLibrarySources = tasks.register<ExtractSources>("extractLibrarySources") {
    sourceJars.from(librarySources)
    // FFmpeg 没有 tvOS 的二进制, 由 src/appleMain 中的 FFmpegKit 代替
    exclude("iosMain/org/openani/mediamp/ffmpeg/**")
    into(layout.buildDirectory.dir("library-sources"))
}

kotlin {
    tvosArm64()
    tvosSimulatorArm64()
    applyDefaultHierarchyTemplate()

    compilerOptions {
        freeCompilerArgs.add("-Xexpect-actual-classes")
        optIn.addAll(
            "com.generalk1ng.sokkuri.SokkuriInternalApi",
            "kotlinx.cinterop.ExperimentalForeignApi",
        )
    }

    fun sources(sourceSet: String) = files(layout.buildDirectory.dir("library-sources/$sourceSet")).builtBy(extractLibrarySources)

    sourceSets.commonMain {
        kotlin.srcDir(sources("commonMain"))
        dependencies {
            api(libs.androidx.room.runtime)
            api(libs.paging.common)
            api(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.datetime)
            api(libs.kotlinx.io.core)
            api(libs.kotlinx.serialization.json)
            api(libs.ktor.client.core)
            implementation(libs.atomicfu)
            implementation(project.dependencies.platform("org.kotlincrypto.hash:bom:0.8.0"))
            implementation("org.kotlincrypto.hash:md")
            implementation("org.kotlincrypto.hash:sha1")
            implementation("org.kotlincrypto.hash:sha2")
            implementation("org.kotlincrypto.macs:hmac-sha1:0.8.0")
        }
    }
    sourceSets.appleMain {
        kotlin.srcDir(sources("jvmNativeMain"))
        kotlin.srcDir(sources("appleMain"))
        kotlin.srcDir(sources("iosMain"))
        dependencies {
            api(libs.ktor.client.darwin)
        }
    }
}
