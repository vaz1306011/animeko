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

    private enum Section { case playback, danmaku }

    @State private var section = Section.playback
    @State private var danmaku = DanmakuSettingsModel()

    var body: some View {
        VStack(alignment: .leading, spacing: 40) {
            Text("设置").font(.title2).bold()
            Picker("分类", selection: $section) {
                Text("播放").tag(Section.playback)
                Text("弹幕").tag(Section.danmaku)
            }
            .pickerStyle(.segmented)
            .focusSection()
            switch section {
            case .playback: PlaybackSettingsView(application: application)
            case .danmaku: DanmakuSettingsView(model: danmaku)
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading)
        .padding(.top, 40)
        .background(.regularMaterial)
        .onAppear { danmaku.start(application: application) }
        .onDisappear { danmaku.close() }
    }
}
