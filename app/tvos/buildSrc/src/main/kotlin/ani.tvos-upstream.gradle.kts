/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */


// 编译上游源码的 tvOS 模块. 编译选项与 opt-in 需要与仓库根的 build-logic 保持一致.

plugins {
    id("org.jetbrains.kotlin.multiplatform")
    id("org.jetbrains.kotlin.plugin.serialization")
}

kotlin {
    tvosArm64()
    tvosSimulatorArm64()
    applyDefaultHierarchyTemplate()

    compilerOptions {
        progressiveMode = true
        freeCompilerArgs.addAll(
            "-Xexpect-actual-classes",
            "-Xdont-warn-on-error-suppression",
            "-Xannotation-target-all",
            "-Xannotation-default-target=param-property",
        )
        optIn.addAll(
            "kotlin.ExperimentalStdlibApi",
            "kotlin.ExperimentalSubclassOptIn",
            "kotlin.contracts.ExperimentalContracts",
            "kotlin.experimental.ExperimentalTypeInference",
            "kotlin.time.ExperimentalTime",
            "kotlin.uuid.ExperimentalUuidApi",
            "kotlinx.coroutines.ExperimentalCoroutinesApi",
            "kotlinx.coroutines.FlowPreview",
            "kotlinx.serialization.ExperimentalSerializationApi",
        )
    }
}
