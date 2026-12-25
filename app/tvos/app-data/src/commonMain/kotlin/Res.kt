/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

@file:Suppress("PackageDirectoryMismatch")

package me.him188.ani.app.data

/** 代替 Compose 生成的资源访问类. 上游只用它读取图片验证码模型, 而 tvOS 无法打开需要验证码的网页. */
internal object Res {
    @Suppress("RedundantSuspendModifier")
    suspend fun readBytes(path: String): ByteArray = throw UnsupportedOperationException("Resource is not bundled: $path")

    fun getUri(path: String): String = throw UnsupportedOperationException("Resource is not bundled: $path")
}
