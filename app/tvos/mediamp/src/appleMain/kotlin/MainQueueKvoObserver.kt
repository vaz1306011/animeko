/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */


package org.openani.mediamp.avkit

import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.interpretObjCPointer
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.staticCFunction
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue
import platform.objc.class_addMethod
import platform.objc.object_getClass
import platform.objc.sel_registerName

/**
 * 在主队列回调 [onChange] 的 KVO observer, 替代 mediamp-avkit 中依赖 cinterop 的同名类.
 *
 * KVO 按 selector 派发 `observeValueForKeyPath:ofObject:change:context:`, 不要求声明遵循协议,
 * 因此直接通过 Objective-C runtime 把该方法加到这个类上.
 */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
internal class MainQueueKvoObserver(
    private val onChange: () -> Unit,
) : NSObject() {
    init {
        // 重复添加时返回 false 且不产生影响
        class_addMethod(
            object_getClass(this),
            sel_registerName("observeValueForKeyPath:ofObject:change:context:"),
            staticCFunction(::observeValue).reinterpret(),
            "v@:@@@^v",
        )
    }

    fun notifyOnMain() {
        dispatch_async(dispatch_get_main_queue()) { onChange() }
    }
}

@Suppress("UNUSED_PARAMETER")
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private fun observeValue(
    self: COpaquePointer?,
    selector: COpaquePointer?,
    keyPath: COpaquePointer?,
    ofObject: COpaquePointer?,
    change: COpaquePointer?,
    context: COpaquePointer?,
) {
    if (self == null) return
    interpretObjCPointer<MainQueueKvoObserver>(self.rawValue).notifyOnMain()
}
