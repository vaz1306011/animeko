/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

@file:Suppress("PackageDirectoryMismatch")

package androidx.compose.ui.graphics

import androidx.compose.runtime.Immutable
import kotlin.jvm.JvmInline

/** sRGB 颜色. 编码与 Compose 相同: 高 32 位为 ARGB, 低 6 位为色彩空间 (sRGB 为 0). */
@Immutable
@JvmInline
value class Color(val value: ULong) {
    override fun toString(): String = "Color(0x${value.toString(16)})"

    companion object {
        val Black = Color(0xFF000000)
        val White = Color(0xFFFFFFFF)
        val Transparent = Color(0x00000000)
        val Unspecified = Color(0x10UL)
    }
}

fun Color(color: Long): Color = Color((color shl 32).toULong())

fun Color(color: Int): Color = Color(color.toULong() shl 32)

fun Color.toArgb(): Int = (value shr 32).toInt()

@Immutable
data class Shadow(
    val color: Color = Color.Black,
    val blurRadius: Float = 0f,
)

@JvmInline
value class StrokeJoin internal constructor(@Suppress("unused") private val value: Int) {
    companion object {
        val Miter = StrokeJoin(0)
        val Round = StrokeJoin(1)
        val Bevel = StrokeJoin(2)
    }
}
