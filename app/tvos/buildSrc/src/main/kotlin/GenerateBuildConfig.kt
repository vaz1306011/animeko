/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction

/** 生成 `AniBuildConfigIos`. 名称与上游相同, 因为上游的 iOS 源集会引用它. */
abstract class GenerateBuildConfig : DefaultTask() {
    @get:Input
    abstract val versionName: Property<String>

    /** 其他字符串属性 */
    @get:Input
    abstract val fields: MapProperty<String, String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun generate() {
        fun literal(value: String) =
            "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("$", "\\$") + "\""

        val properties = (mapOf("versionName" to versionName.get()) + fields.get())
            .map { (name, value) -> "    override val $name: String = ${literal(value)}" }
            .joinToString("\n")
        outputDirectory.get().asFile.resolve("AniBuildConfigIos.kt").writeText(
            """
            |package me.him188.ani.app.platform
            |
            |object AniBuildConfigIos : AniBuildConfig {
            |$properties
            |    override val isDebug: Boolean = false
            |    override val sentryEnabled: Boolean = false
            |    override val analyticsEnabled: Boolean = false
            |}
            |
            """.trimMargin(),
        )
    }
}
