/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

@file:Suppress("PackageDirectoryMismatch")

package androidx.compose.ui.util

inline fun <T> List<T>.fastAll(predicate: (T) -> Boolean): Boolean {
    for (index in indices) {
        if (!predicate(get(index))) return false
    }
    return true
}

inline fun <T> List<T>.fastFirstOrNull(predicate: (T) -> Boolean): T? {
    for (index in indices) {
        val item = get(index)
        if (predicate(item)) return item
    }
    return null
}

inline fun <T, K> List<T>.fastDistinctBy(selector: (T) -> K): List<T> {
    val keys = HashSet<K>(size)
    val result = ArrayList<T>(size)
    for (index in indices) {
        val item = get(index)
        if (keys.add(selector(item))) result.add(item)
    }
    return result
}

fun packInts(val1: Int, val2: Int): Long = (val1.toLong() shl 32) or (val2.toLong() and 0xFFFFFFFF)
