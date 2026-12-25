/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

@file:Suppress("PackageDirectoryMismatch")

package androidx.compose.ui.text.font

import androidx.compose.runtime.Immutable

@Immutable
data class FontWeight(val weight: Int) {
    companion object {
        val W400 = FontWeight(400)
        val W500 = FontWeight(500)
        val W600 = FontWeight(600)
        val W700 = FontWeight(700)
    }
}
