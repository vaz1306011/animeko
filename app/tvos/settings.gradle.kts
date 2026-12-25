/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

// tvOS 版是独立的 Gradle 构建, 不属于仓库根构建: 根构建的任何文件都不引用这里.
// 依赖版本取自仓库根的 version catalog, 源码直接引用仓库内各模块的源集目录.

rootProject.name = "animeko-tvos"

pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
        google()
    }
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.PREFER_SETTINGS
    @Suppress("UnstableApiUsage")
    repositories {
        mavenCentral()
        google()
    }
    versionCatalogs {
        create("libs") {
            from(files("../../gradle/libs.versions.toml"))
        }
    }
}

include(":mediamp")
include(":base")
include(":core")
include(":third-party")
include(":compose-stubs")
include(":app-data")
include(":application")
include(":framework")
