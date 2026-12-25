/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

// Compose UI 没有 tvOS 目标. 上游的业务代码只用到其中少量数据类型 (颜色, 尺寸, 语言等),
// 这里用相同的包名和签名提供它们. 会被序列化的类型 (Color) 必须与 Compose 的编码一致.

plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("org.jetbrains.kotlin.plugin.compose")
}

kotlin {
    tvosArm64()
    tvosSimulatorArm64()

    sourceSets.commonMain.dependencies {
        api(libs.compose.runtime)
    }
}
