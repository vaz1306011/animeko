/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

import org.gradle.api.file.ArchiveOperations
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DuplicatesStrategy
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.Sync
import javax.inject.Inject

/** 解压第三方库的源码包. 源码包的顶层目录是源集名称. */
abstract class ExtractSources : Sync() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val sourceJars: ConfigurableFileCollection

    @get:Inject
    protected abstract val archives: ArchiveOperations

    init {
        val archives = archives
        from(sourceJars.elements.map { jars -> jars.map { archives.zipTree(it) } })
        exclude("META-INF/**")
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
    }
}
