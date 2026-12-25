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
final class PlaybackSettingsModel {
    private(set) var state: TvPlaybackSettingsState?

    @ObservationIgnored
    private var settings: TvPlaybackSettings?

    func start(application: TvApplication) {
        guard settings == nil else { return }
        settings = TvPlaybackSettings(application: application) { [weak self] state in
            MainActor.assumeIsolated { self?.state = state }
        }
    }

    func close() {
        settings?.close()
        settings = nil
    }

    func toggle(_ option: TvPlaybackOption) {
        guard let state else { return }
        settings?.setEnabled(option: option, enabled: !state.isEnabled(option: option))
    }

    func setSpeed(_ speed: Float) { settings?.setSpeed(speed: speed) }
}

struct PlaybackSettingsView: View {
    let application: TvApplication

    private static let options: [TvPlaybackOption] = [
        .autoPlayNext, .autoMarkWatched, .skipOpEd, .autoSwitchSource, .rememberSpeed,
    ]

    @State private var model = PlaybackSettingsModel()

    var body: some View {
        ScrollView {
            if let state = model.state {
                VStack(spacing: 24) {
                    ForEach(Self.options, id: \.self) { option in
                        row(option, isEnabled: state.isEnabled(option: option))
                    }
                    // 一直显示这一行, 否则插入时会丢失焦点
                    Menu {
                        ForEach(state.speedOptions.map(\.floatValue), id: \.self) { speed in
                            Button { model.setSpeed(speed) } label: {
                                if speed == state.speed {
                                    Label(speed.speedText, systemImage: "checkmark")
                                } else {
                                    Text(speed.speedText)
                                }
                            }
                        }
                    } label: {
                        LabeledContent("默认倍速", value: state.speed.speedText).padding(.vertical, 8)
                    }
                    .disabled(state.isEnabled(option: .rememberSpeed))
                }
                .frame(width: 1100)
                .padding(40)
                .frame(maxWidth: .infinity)
            }
        }
        .scrollClipDisabled()
        .onAppear { model.start(application: application) }
        .onDisappear { model.close() }
    }

    private func row(_ option: TvPlaybackOption, isEnabled: Bool) -> some View {
        Button { model.toggle(option) } label: {
            HStack(spacing: 40) {
                VStack(alignment: .leading, spacing: 4) {
                    Text(option.title)
                    Text(option.message).font(.caption).foregroundStyle(.secondary)
                }
                Spacer()
                Text(isEnabled ? "开" : "关").foregroundStyle(.secondary)
            }
            .padding(.vertical, 8)
        }
        .accessibilityLabel(option.title)
        .accessibilityValue(isEnabled ? "开" : "关")
    }
}

extension Float {
    /// 例如 `1×`, `1.25×`
    var speedText: String { "\(formatted(.number.precision(.fractionLength(0...2))))×" }
}

private extension TvPlaybackOption {
    var title: String {
        switch self {
        case .autoPlayNext: "自动连播"
        case .autoMarkWatched: "自动标记看过"
        case .skipOpEd: "跳过片头和片尾"
        case .autoSwitchSource: "出错时自动换源"
        case .rememberSpeed: "记住倍速"
        default: name
        }
    }

    var message: String {
        switch self {
        case .autoPlayNext: "播放结束后自动播放下一集"
        case .autoMarkWatched: "播放到 90% 时标记这一集为看过"
        case .skipOpEd: "播放到片头或片尾时显示跳过按钮，只对部分剧集有效"
        case .autoSwitchSource: "视频无法播放时尝试其他数据源"
        case .rememberSpeed: "播放时选择的倍速也用于之后的播放"
        default: ""
        }
    }
}
