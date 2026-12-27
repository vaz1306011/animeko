/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */


// 与 UI 无关的上游模块: 网络客户端, 数据源, 弹幕, BT 接口.

plugins {
    id("ani.tvos-upstream")
}

compileUpstreamModules(
    "utils/serialization",
    "utils/coroutines",
    "utils/ktor-client",
    "utils/jsonpath",
    "utils/ip-parser",
    "utils/analytics",
    "client",
    "datasource/api",
    "datasource/core",
    "datasource/bt/mikan",
    "datasource/jellyfin",
    "datasource/ikaros",
    "danmaku/api",
    "danmaku/dandanplay",
    "torrent/api",
    "torrent/anitorrent",
)

// 发送请求前把 http 换成 https
patchUpstreamFile(
    sourceSet = "appleMain",
    path = "utils/ktor-client/src/appleMain/kotlin/DefaultClient.apple.kt",
    original = "actual fun getPlatformKtorEngine(): HttpClientEngineFactory<*> = Darwin\n",
    replacement = "actual fun getPlatformKtorEngine(): HttpClientEngineFactory<*> = HttpsUpgradingDarwin\n",
)

kotlin {
    sourceSets.commonMain {
        kotlin.srcDir(upstreamRoot.resolve("client/src/commonMain/gen"))
        dependencies {
            api(project(":base"))
            api(project(":mediamp"))
            api(libs.kotlinx.serialization.json)
            api(libs.kotlinx.serialization.protobuf)
            api(libs.ktor.client.core)
            api(libs.ktor.client.auth)
            api(libs.ktor.client.logging)
            api(libs.ktor.client.content.negotiation)
            api(libs.ktor.serialization.kotlinx.json)
            api(libs.jsonpathkt.kotlinx)
        }
    }
    sourceSets.appleMain {
        dependencies {
            api(libs.ktor.client.darwin)
        }
    }
    sourceSets.commonTest.dependencies {
        implementation(kotlin("test"))
    }
}
