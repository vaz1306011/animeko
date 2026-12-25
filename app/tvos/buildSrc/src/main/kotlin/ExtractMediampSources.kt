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
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.Sync
import javax.inject.Inject

/**
 * 解压 mediamp 源码, 并去掉其中依赖 cinterop 的 KVO observer.
 *
 * mediamp 用 cinterop 声明 NSKeyValueObserving 协议, 而 cinterop 只能在 macOS 上生成.
 * 同名的替代实现在 `src/appleMain/kotlin/MainQueueKvoObserver.kt`.
 */
abstract class ExtractMediampSources : Sync() {
    /** 各 mediamp 模块的源码包 */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val sourceJars: ConfigurableFileCollection

    @get:Inject
    protected abstract val archives: ArchiveOperations

    init {
        val archives = archives
        from(sourceJars.elements.map { jars -> jars.map { archives.zipTree(it) } })
    }

    override fun copy() {
        super.copy()
        val file = destinationDir.resolve("appleMain/AVKitMediampPlayer.kt")
        val original = file.readText()
        val protocolImport = "import platform.Foundation.NSKeyValueObservingProtocol\n"
        val observerClass = Regex(
            """@OptIn\(ExperimentalForeignApi::class\)\nprivate class MainQueueKvoObserver\([\s\S]*?\n}\n""",
        )
        check(protocolImport in original && observerClass.findAll(original).count() == 1) {
            "mediamp 的 AVKitMediampPlayer.kt 结构有变化, 需要检查 KVO observer 的替换规则"
        }
        file.writeText(original.replace(protocolImport, "").replace(observerClass, ""))
    }
}
