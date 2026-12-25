/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */


// 上游的基础工具模块.
// utils/xml 的 expect class 在 Apple 平台上 actual 为 ksoup 的 typealias. 它与使用方放在同一个编译单元时
// 会触发 Kotlin 编译器崩溃 ("No override for FUN name:getElementsByTag"), 所以这些模块不能并入 :core.

plugins {
    id("ani.tvos-upstream")
}

compileUpstreamModules(
    "utils/platform",
    "utils/intellij-annotations",
    "utils/logging",
    "utils/io",
    "utils/xml",
)

kotlin {
    sourceSets.commonMain.dependencies {
        api(libs.atomicfu)
        api(libs.androidx.collection)
        api(libs.kotlinx.coroutines.core)
        api(libs.kotlinx.datetime)
        api(libs.kotlinx.io.core)
        api(libs.kotlinx.collections.immutable)
        api(libs.kotlinx.serialization.core)
    }
    sourceSets.nativeMain.dependencies {
        api(libs.ksoup)
        api(libs.ksoup.kotlinx)
    }
}
