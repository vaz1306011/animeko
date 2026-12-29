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

@MainActor
@Observable
final class NsfwSettingsModel {
    private(set) var mode: TvNsfwMode?

    @ObservationIgnored
    private var settings: TvNsfwSettings?

    func start(application: TvApplication) {
        guard settings == nil else { return }
        settings = TvNsfwSettings(application: application) { [weak self] mode in
            MainActor.assumeIsolated { self?.mode = mode }
        }
    }

    deinit { settings?.close() }

    func setMode(_ mode: TvNsfwMode) { settings?.setMode(mode: mode) }
}

private extension TvNsfwMode {
    var title: String {
        switch self {
        case .hide: "隐藏"
        case .blur: "模糊"
        case .display: "显示"
        default: name
        }
    }

    var message: String {
        switch self {
        case .hide: "不在列表中显示"
        case .blur: "在列表中模糊封面"
        case .display: "与其他条目相同"
        default: ""
        }
    }
}

/// 由所有账号共用的设置, 从「我的」打开. 布局与系统的「设置」相同: 左侧为图标和标题, 右侧为列表.
struct SettingsView: View {
    let application: TvApplication

    // 进入下一级时也会触发 onDisappear, 因此在离开设置, 释放 model 时才停止读取
    @State private var playback = PlaybackSettingsModel()
    @State private var source = SourceSettingsModel()
    @State private var danmaku = DanmakuSettingsModel()
    @State private var nsfw = NsfwSettingsModel()

    var body: some View {
        SettingsPage(title: "设置", systemImage: "gearshape.fill", message: "由这台电视上的所有账号共用") {
            NavigationLink("播放") { PlaybackSettingsView(model: playback) }
            NavigationLink("数据源") { SourceSettingsView(model: source) }
            NavigationLink("弹幕") { DanmakuSettingsView(model: danmaku) }
            if let mode = nsfw.mode {
                SettingsPicker(
                    title: "NSFW 内容", systemImage: "eye.slash",
                    options: [TvNsfwMode.hide, .blur, .display], selection: mode, text: \.title,
                    message: \.message, onSelect: nsfw.setMode
                )
            }
        }
        .onAppear {
            playback.start(application: application)
            source.start(application: application)
            danmaku.start(application: application)
            nsfw.start(application: application)
        }
    }
}

/// 一级设置, 左侧为图标和标题, 右侧为列表.
struct SettingsPage<Content: View>: View {
    let title: String
    let systemImage: String
    var message = ""
    @ViewBuilder let content: Content

    var body: some View {
        SettingsColumns {
            VStack(spacing: 24) {
                Image(systemName: systemImage)
                    .font(.system(size: 160))
                    .foregroundStyle(.secondary)
                    .frame(height: 220)
                    .accessibilityHidden(true)
                Text(title).font(.title2).bold()
                if !message.isEmpty {
                    Text(message).font(.callout).foregroundStyle(.secondary).multilineTextAlignment(.center)
                }
            }
        } content: {
            content
        }
    }
}

/// 设置的左右两栏. `content` 为右侧列表的内容.
struct SettingsColumns<Leading: View, Content: View>: View {
    @ViewBuilder let leading: Leading
    @ViewBuilder let content: Content

    var body: some View {
        HStack(spacing: 80) {
            leading.frame(maxWidth: .infinity)
            List { content }
                // 焦点所在的行比列表宽
                .scrollClipDisabled()
                .frame(maxWidth: .infinity)
        }
    }
}

/// 列表中一行的标题和说明.
struct SettingsLabel: View {
    let title: String
    var message = ""

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(title).lineLimit(1)
            if !message.isEmpty {
                Text(message).font(.caption).foregroundStyle(.secondary).lineLimit(2)
            }
        }
    }
}

/// 列表中显示当前的值的一行.
struct SettingsValueLabel: View {
    let title: String
    var message = ""
    let value: String

    var body: some View {
        LabeledContent {
            Text(value).lineLimit(1)
        } label: {
            SettingsLabel(title: title, message: message)
        }
    }
}

/// 列表中打开选项页的一行.
struct SettingsPicker<Value: Hashable>: View {
    let title: String
    let systemImage: String
    let options: [Value]
    let selection: Value
    let text: (Value) -> String
    /// 选项页中每个选项的说明
    var message: (Value) -> String = { _ in "" }
    let onSelect: (Value) -> Void

    var body: some View {
        NavigationLink {
            SettingsOptionsPage(picker: self)
        } label: {
            SettingsValueLabel(title: title, value: text(selection))
        }
    }
}

private struct SettingsOptionsPage<Value: Hashable>: View {
    let picker: SettingsPicker<Value>

    @Environment(\.dismiss) private var dismiss
    @FocusState private var focused: Value?

    var body: some View {
        SettingsPage(title: picker.title, systemImage: picker.systemImage) {
            ForEach(picker.options, id: \.self) { option in
                Button {
                    picker.onSelect(option)
                    dismiss()
                } label: {
                    HStack {
                        SettingsLabel(title: picker.text(option), message: picker.message(option))
                        Spacer()
                        if option == picker.selection { Image(systemName: "checkmark") }
                    }
                }
                .focused($focused, equals: option)
                .accessibilityAddTraits(option == picker.selection ? .isSelected : [])
            }
        }
        .defaultFocus($focused, picker.selection)
    }
}
