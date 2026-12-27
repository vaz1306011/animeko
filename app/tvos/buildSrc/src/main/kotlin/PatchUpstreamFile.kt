/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

import org.gradle.api.DefaultTask
import org.gradle.api.Project
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.kotlin.dsl.getByType
import org.gradle.kotlin.dsl.register
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension

/** 复制上游的一个源文件, 并替换其中的一段代码. 见 [patchUpstreamFile]. */
abstract class PatchUpstreamFile : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val source: RegularFileProperty

    @get:Input
    abstract val original: Property<String>

    @get:Input
    abstract val replacement: Property<String>

    @get:OutputDirectory
    abstract val outputDirectory: DirectoryProperty

    @TaskAction
    fun patch() {
        val file = source.get().asFile
        val text = file.readText()
        check(text.split(original.get()).size == 2) {
            "上游的 ${file.name} 有变化, 需要检查替换规则: 应当正好有一处 `${original.get()}`"
        }
        outputDirectory.get().asFile.resolve("${file.nameWithoutExtension}.patched.kt")
            .writeText(text.replace(original.get(), replacement.get()))
    }
}

/**
 * 编译上游的 [path] 时把 [original] 换成 [replacement]. 只替换需要的代码, 使上游在同一文件中的其他修改直接生效.
 *
 * @param sourceSet 上游的文件所在的本构建的源集
 * @param path 相对仓库根的路径. 所在的模块必须已经由 [compileUpstreamModules] 加入
 */
fun Project.patchUpstreamFile(sourceSet: String, path: String, original: String, replacement: String) {
    val file = upstreamRoot.resolve(path)
    check(file.isFile) { "上游文件不存在或已移动: $path" }
    val name = file.name.split('.', '-').joinToString("") { it.replaceFirstChar(Char::uppercase) }
    val task = tasks.register<PatchUpstreamFile>("patch$name") {
        source.set(file)
        this.original.set(original)
        this.replacement.set(replacement)
        outputDirectory.set(layout.buildDirectory.dir("generated/patched-upstream/$name"))
    }
    extensions.getByType<KotlinMultiplatformExtension>().sourceSets.named(sourceSet) {
        kotlin.exclude("**/${file.name}")
        kotlin.srcDir(task)
    }
}
