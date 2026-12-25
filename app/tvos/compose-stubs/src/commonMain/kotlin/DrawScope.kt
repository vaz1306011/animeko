/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

@file:Suppress("PackageDirectoryMismatch")

package androidx.compose.ui.graphics.drawscope

import androidx.compose.ui.graphics.StrokeJoin

sealed class DrawStyle

data class Stroke(
    val width: Float = 0f,
    val miter: Float = 4f,
    val join: StrokeJoin = StrokeJoin.Miter,
) : DrawStyle()
