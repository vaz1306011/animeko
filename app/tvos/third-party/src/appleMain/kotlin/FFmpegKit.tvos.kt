/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

package org.openani.mediamp.ffmpeg

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** tvOS 没有 FFmpeg 运行库, 执行命令总是失败. 仅影响合并已下载的视频分片. */
public actual class FFmpegKit public actual constructor() {
    public actual companion object {
        public actual val pendingExecutions: StateFlow<Int> = MutableStateFlow(0).asStateFlow()

        public actual fun setLogHandler(handler: FFmpegLogHandler?) {}

        public actual fun setRuntimeLibraryDirectory(path: String, extractRuntimeLibrary: Boolean) {}

        public actual fun useDefaultRuntimeLibraryDirectory() {}
    }

    public actual suspend fun execute(args: List<String>): FFmpegResult = execute(args, null)

    public actual suspend fun execute(args: List<String>, logHandler: FFmpegLogHandler?): FFmpegResult =
        throw UnsupportedOperationException("FFmpeg is not available on tvOS")
}
