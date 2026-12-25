/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

@file:Suppress("PackageDirectoryMismatch", "UnusedReceiverParameter", "ObjectPropertyName")

package me.him188.ani.app.ui.lang

import org.jetbrains.compose.resources.StringResource

/** 上游 `app-lang` 中被业务代码引用的字符串. */
object Lang

val Lang.main_screen_page_exploration get() = StringResource("main_screen_page_exploration")
val Lang.main_screen_page_collection get() = StringResource("main_screen_page_collection")
val Lang.main_screen_page_cache_management get() = StringResource("main_screen_page_cache_management")
