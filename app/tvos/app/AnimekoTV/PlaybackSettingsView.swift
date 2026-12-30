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

    deinit { settings?.close() }

    func toggle(_ option: TvPlaybackOption) {
        guard let state else { return }
        settings?.setEnabled(option: option, enabled: !state.isEnabled(option: option))
    }

    func setSpeed(_ speed: Float) { settings?.setSpeed(speed: speed) }

    func setSpeedRange(min: Float, max: Float) { settings?.setSpeedRange(min: min, max: max) }

    func setSkipSeconds(_ seconds: Int32) { settings?.setSkipSeconds(seconds: seconds) }

    func setAdFilterMode(_ mode: TvAdFilterMode) { settings?.setAdFilterMode(mode: mode) }

    func setVideoEnhancement(_ mode: TvVideoEnhancement) { settings?.setVideoEnhancement(mode: mode) }
}

struct PlaybackSettingsView: View {
    private static let options: [TvPlaybackOption] = [
        .autoPlayNext, .autoMarkWatched, .skipOpEd, .autoSwitchSource, .rememberSpeed,
    ]

    let model: PlaybackSettingsModel

    var body: some View {
        SettingsPage(title: "播放", systemImage: "play.rectangle.fill") {
            if let state = model.state {
                ForEach(Self.options, id: \.self) { option in
                    Toggle(isOn: Binding(
                        get: { state.isEnabled(option: option) }, set: { _ in model.toggle(option) }
                    )) {
                        SettingsLabel(title: option.title, message: option.message)
                    }
                }
                SettingsPicker(
                    title: "跳过片头和片尾的长度", systemImage: "forward.end",
                    options: [80, 85, 90], selection: state.skipSeconds, text: { "\($0) 秒" },
                    onSelect: model.setSkipSeconds
                )
                .disabled(!state.isEnabled(option: .skipOpEd))
                // 一直显示这一行, 否则插入时会丢失焦点
                SettingsPicker(
                    title: "默认倍速", systemImage: "gauge.with.needle",
                    options: state.speedOptions.map(\.floatValue), selection: state.speed, text: \.speedText,
                    onSelect: model.setSpeed
                )
                .disabled(state.isEnabled(option: .rememberSpeed))
                SettingsPicker(
                    title: "最低倍速", systemImage: "tortoise",
                    options: state.minSpeedOptions.map(\.floatValue), selection: state.minSpeed, text: \.speedText,
                    onSelect: { model.setSpeedRange(min: $0, max: state.maxSpeed) }
                )
                SettingsPicker(
                    title: "最高倍速", systemImage: "hare",
                    options: state.maxSpeedOptions.map(\.floatValue), selection: state.maxSpeed, text: \.speedText,
                    onSelect: { model.setSpeedRange(min: state.minSpeed, max: $0) }
                )
                SettingsPicker(
                    title: "过滤贴片广告", systemImage: "rectangle.badge.minus",
                    options: [TvAdFilterMode.all, .smart, .off], selection: state.adFilterMode, text: \.title,
                    message: \.message, onSelect: model.setAdFilterMode
                )
                if VideoEnhancementView.isSupported {
                    SettingsPicker(
                        title: "默认画质增强", systemImage: "wand.and.stars",
                        options: TvVideoEnhancement.selectable, selection: state.videoEnhancement, text: \.title,
                        message: \.message, onSelect: model.setVideoEnhancement
                    )
                }
            }
        }
    }
}

extension Float {
    /// 例如 `1×`, `1.25×`
    var speedText: String { "\(formatted(.number.precision(.fractionLength(0...2))))×" }
}

private extension TvAdFilterMode {
    var title: String {
        switch self {
        case .all: "全开"
        case .smart: "智能"
        case .off: "关闭"
        default: name
        }
    }

    var message: String {
        switch self {
        case .all: "过滤所有数据源。识别广告会让视频晚 1-4 秒开播，最多 8 秒"
        case .smart: "只过滤订阅标记为含有广告的数据源。无法播放时可以关闭"
        case .off: "不过滤视频中插入的广告"
        default: ""
        }
    }
}

extension TvVideoEnhancement {
    static let selectable: [TvVideoEnhancement] = [.off, .performance, .quality]

    var title: String {
        switch self {
        case .off: "关闭"
        case .performance: "性能优先"
        case .quality: "最高质量"
        default: name
        }
    }

    var message: String {
        switch self {
        case .off: "显示原来的画面"
        case .performance: "用 Anime4K 修复线条，适合大部分视频"
        case .quality: "用 Anime4K 修复线条并放大到两倍，画面卡顿时请使用性能优先"
        default: ""
        }
    }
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
