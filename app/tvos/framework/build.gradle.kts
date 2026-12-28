/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

// 供 Xcode 使用的 framework. Xcode 工程的构建阶段会调用 embedAndSignAppleFrameworkForXcode.

plugins {
    id("org.jetbrains.kotlin.multiplatform")
}

kotlin {
    listOf(tvosArm64(), tvosSimulatorArm64()).forEach { target ->
        target.binaries.framework {
            baseName = "AnimekoKit"
            isStatic = true
            binaryOption("bundleId", "org.openani.animeko.tvos.kit")
        }
    }

    sourceSets.commonMain.dependencies {
        implementation(project(":application"))
    }
    sourceSets.commonTest.dependencies {
        implementation(kotlin("test"))
        implementation(libs.kotlinx.coroutines.test)
    }
}
