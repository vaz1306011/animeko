/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */


import org.gradle.api.Project
import org.gradle.api.provider.Provider
import org.gradle.kotlin.dsl.getByType
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import java.util.Properties

/** 上游源集 -> 本构建的源集. iOS 源集归入 appleMain, 因为本构建只有 tvOS 目标. */
private val sourceSetMapping = mapOf(
    "commonMain" to "commonMain",
    "skikoMain" to "nativeMain",
    "nativeMain" to "nativeMain",
    "appleMain" to "appleMain",
    "iosMain" to "appleMain",
    "iosArm64Main" to "tvosArm64Main",
    "iosSimulatorArm64Main" to "tvosSimulatorArm64Main",
)

/** 仓库根目录 */
val Project.upstreamRoot get() = rootDir.resolve("../..")

/**
 * 把上游模块的源码加入当前 tvOS 模块. 直接引用上游的源集目录, 不复制源码.
 *
 * @param modules 上游模块相对仓库根的目录, 例如 `utils/io`
 */
fun Project.compileUpstreamModules(vararg modules: String) {
    val kotlin = extensions.getByType<KotlinMultiplatformExtension>()
    for (module in modules) {
        val directory = upstreamRoot.resolve(module)
        check(directory.resolve("build.gradle.kts").isFile) { "上游模块不存在或已移动: $module" }
        val src = directory.resolve("src")
        for ((upstream, target) in sourceSetMapping) {
            kotlin.sourceSets.named(target) {
                this.kotlin.srcDir(src.resolve("$upstream/kotlin"))
            }
        }
    }
}

/** 读取仓库根 `local.properties` 或 `gradle.properties` 中的属性, 前者优先. */
fun Project.upstreamProperty(name: String): Provider<String> {
    fun read(file: String): Provider<String> =
        providers.fileContents(rootProject.layout.projectDirectory.file("../../$file")).asText
            .map { text -> Properties().apply { load(text.reader()) }.getProperty(name).orEmpty() }
            .filter { it.isNotEmpty() }
    return read("local.properties").orElse(read("gradle.properties"))
}
