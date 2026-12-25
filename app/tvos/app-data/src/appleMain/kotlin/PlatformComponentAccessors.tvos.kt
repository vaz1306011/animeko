/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

@file:Suppress("PackageDirectoryMismatch")

package me.him188.ani.app.platform.features

import me.him188.ani.app.platform.Context

/** 音量和亮度由电视与遥控器控制, App 无法调节. */
internal actual fun getComponentAccessorsImpl(context: Context): PlatformComponentAccessors =
    TvosPlatformComponentAccessors

private object TvosPlatformComponentAccessors : PlatformComponentAccessors {
    override val audioManager: AudioManager? get() = null
}
