/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

import AnimekoKit
import SwiftUI

/// 由所有账号共用的设置, 从「我的」打开.
struct SettingsView: View {
    let application: TvApplication

    @State private var danmaku = DanmakuSettingsModel()

    var body: some View {
        VStack(alignment: .leading, spacing: 40) {
            Text("设置").font(.title2).bold()
            Text("弹幕").font(.title3)
            DanmakuSettingsView(model: danmaku)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        .padding(.top, 40)
        .background(.regularMaterial)
        .onAppear { danmaku.start(application: application) }
        .onDisappear { danmaku.close() }
    }
}
