/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

@file:Suppress("PackageDirectoryMismatch")

package androidx.compose.ui.unit

import androidx.compose.runtime.Immutable
import kotlin.jvm.JvmInline

@Immutable
@JvmInline
value class Dp(val value: Float) : Comparable<Dp> {
    operator fun plus(other: Dp): Dp = Dp(value + other.value)
    operator fun minus(other: Dp): Dp = Dp(value - other.value)
    operator fun div(other: Dp): Float = value / other.value
    operator fun times(other: Float): Dp = Dp(value * other)
    operator fun times(other: Int): Dp = Dp(value * other)
    operator fun div(other: Float): Dp = Dp(value / other)
    operator fun div(other: Int): Dp = Dp(value / other)
    override fun compareTo(other: Dp): Int = value.compareTo(other.value)
    override fun toString(): String = "$value.dp"

    companion object {
        val Unspecified = Dp(Float.NaN)
    }
}

val Int.dp: Dp get() = Dp(toFloat())
val Float.dp: Dp get() = Dp(this)

/** 以 sp 为单位的字号. */
@Immutable
@JvmInline
value class TextUnit(val value: Float) {
    operator fun times(other: Float): TextUnit = TextUnit(value * other)
    operator fun times(other: Int): TextUnit = TextUnit(value * other)
    operator fun div(other: Float): TextUnit = TextUnit(value / other)
    operator fun div(other: Int): TextUnit = TextUnit(value / other)
    override fun toString(): String = "$value.sp"

    companion object {
        val Unspecified = TextUnit(Float.NaN)
    }
}

val Int.sp: TextUnit get() = TextUnit(toFloat())
val Float.sp: TextUnit get() = TextUnit(this)
