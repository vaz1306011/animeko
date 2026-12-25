/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

// 上游的 App 装配: Koin 模块, 服务器选择和启动任务.

plugins {
    id("ani.tvos-upstream")
}

compileUpstreamModules(
    "app/shared/application",
)

kotlin {
    sourceSets.commonMain {
        kotlin.exclude(
            // Sentry
            "**/platform/AppStartupTasks.kt",
            "**/platform/Tracing.kt",
            "**/platform/trace/ErrorReportImpl.kt",
        )
        dependencies {
            api(project(":app-data"))
        }
    }
    sourceSets.nativeMain {
        kotlin.exclude("**/platform/Tracing.skiko.kt")
    }
    sourceSets.appleMain {
        // iOS 的 Compose 入口和验证码识别
        kotlin.exclude("**/kotlin/ios/**", "ios/**")
    }
}
