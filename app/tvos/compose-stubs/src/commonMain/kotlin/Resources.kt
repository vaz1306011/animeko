/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

@file:Suppress("PackageDirectoryMismatch")

package org.jetbrains.compose.resources

import androidx.compose.runtime.Composable

class StringResource(val key: String)

/** 界面文字由 SwiftUI 提供, 这里只返回 key. */
@Composable
fun stringResource(resource: StringResource): String = resource.key
