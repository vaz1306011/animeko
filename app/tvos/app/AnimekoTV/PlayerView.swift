/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

import AnimekoKit
import AVKit
import SwiftUI
import os

private let logger = Logger(subsystem: "org.openani.animeko.tvos", category: "player")

@MainActor
@Observable
final class PlayerModel {
    /// Apple 提供的公开 HLS 测试流.
    private static let defaultVideoURL =
        "https://devstreaming-cdn.apple.com/videos/streaming/examples/bipbop_16x9/bipbop_16x9_variant.m3u8"

    /// 播放测试流时用于演示弹幕的剧集: 葬送的芙莉莲 第 1 话.
    private static let demoSubjectID = 400602
    private static let demoEpisodeID = 1227087

    private(set) var status = "IDLE"
    private(set) var positionMillis: Int64 = 0
    private(set) var durationMillis: Int64 = -1
    private(set) var errorMessage: String?
    private(set) var lastEvent: String?
    /// 未加载弹幕时为 nil
    private(set) var danmakuCount: Int?

    @ObservationIgnored
    private let application: TvApplication
    @ObservationIgnored
    private var player: TvPlayer!
    @ObservationIgnored
    private var danmakuLoader: TvDanmakuLoader?
    @ObservationIgnored
    let danmakuView = DanmakuHostView()

    var avPlayer: AVPlayer { player.avPlayer }

    init(application: TvApplication) {
        self.application = application
        player = TvPlayer(
            onSnapshot: { [weak self] snapshot in
                MainActor.assumeIsolated { self?.update(snapshot) }
            },
            onEvent: { [weak self] event in
                MainActor.assumeIsolated {
                    logger.notice("event: \(event, privacy: .public)")
                    self?.lastEvent = event
                }
            }
        )
    }

    /// 播放启动参数 `-videoURL <url>` 指定的视频, 未指定时播放测试流.
    ///
    /// 弹幕取自 `-subjectID <id> -episodeID <id>` 指定的剧集. 播放测试流时默认使用演示剧集.
    func start() {
        let arguments = UserDefaults.standard
        let videoURL = arguments.string(forKey: "videoURL")
        player.open(uri: videoURL ?? Self.defaultVideoURL)

        let subjectID = arguments.integer(forKey: "subjectID")
        let episodeID = arguments.integer(forKey: "episodeID")
        if subjectID != 0, episodeID != 0 {
            loadDanmaku(subjectID: subjectID, episodeID: episodeID)
        } else if videoURL == nil {
            loadDanmaku(subjectID: Self.demoSubjectID, episodeID: Self.demoEpisodeID)
        }
    }

    private func loadDanmaku(subjectID: Int, episodeID: Int) {
        danmakuLoader?.close()
        danmakuLoader = TvDanmakuLoader(
            application: application,
            player: player,
            subjectId: Int32(subjectID),
            episodeId: Int32(episodeID),
            onConfig: { [danmakuView] config in
                MainActor.assumeIsolated { danmakuView.apply(config) }
            },
            onCount: { [weak self] count in
                MainActor.assumeIsolated {
                    logger.notice("danmaku count: \(count.intValue)")
                    self?.danmakuCount = count.intValue
                }
            },
            onAdd: { [danmakuView] danmaku in
                MainActor.assumeIsolated { danmakuView.add(danmaku) }
            },
            onRepopulate: { [danmakuView] list, playTimeMillis in
                MainActor.assumeIsolated {
                    danmakuView.repopulate(list, playTimeMillis: playTimeMillis.int64Value)
                }
            }
        )
    }

    private func update(_ snapshot: TvPlaybackSnapshot) {
        if status != snapshot.status.name {
            status = snapshot.status.name
            danmakuView.isPlaying = snapshot.status == .playing
            logger.notice("status: \(self.status, privacy: .public) at \(snapshot.positionMillis) ms")
        }
        positionMillis = snapshot.positionMillis
        durationMillis = snapshot.durationMillis
        errorMessage = snapshot.errorMessage
    }
}

/// 全屏播放测试视频和弹幕, 并在左上角显示 mediamp 回调的播放状态.
///
/// 遥控器操作由系统播放界面直接作用于 AVPlayer, 因此状态能跟随变化就说明 KVO 回调正常.
struct PlayerView: View {
    @State private var model: PlayerModel

    init(application: TvApplication) {
        _model = State(initialValue: PlayerModel(application: application))
    }

    var body: some View {
        VideoPlayer(player: model.avPlayer) {
            // 位于画面之上, 系统播放控件之下
            DanmakuHost(view: model.danmakuView)
                .ignoresSafeArea()
        }
            .ignoresSafeArea()
            .overlay(alignment: .topLeading) {
                VStack(alignment: .leading, spacing: 8) {
                    Text("状态: \(model.status)")
                    Text("进度: \(formatTime(model.positionMillis)) / \(formatTime(model.durationMillis))")
                    if let count = model.danmakuCount {
                        Text("弹幕: \(count) 条")
                    }
                    if let event = model.lastEvent {
                        Text("事件: \(event)")
                    }
                    if let error = model.errorMessage {
                        Text("错误: \(error)")
                    }
                }
                .font(.caption)
                .monospacedDigit()
                .padding(24)
                .background(.black.opacity(0.6), in: .rect(cornerRadius: 16))
                .foregroundStyle(.white)
                .allowsHitTesting(false)
            }
            .task { model.start() }
    }

    private func formatTime(_ millis: Int64) -> String {
        guard millis >= 0 else { return "--:--" }
        let seconds = millis / 1000
        return String(format: "%02lld:%02lld", seconds / 60, seconds % 60)
    }
}
