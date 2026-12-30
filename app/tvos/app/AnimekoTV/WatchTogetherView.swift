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
final class WatchTogetherModel {
    /// 读取完成前为 `nil`. 在房间中时每秒更新
    private(set) var state: TvTogetherState?

    @ObservationIgnored
    private var together: TvWatchTogether?

    /// - Parameter onNavigate: 跟随房主打开剧集, 参数为条目 ID 和剧集 ID
    func start(application: TvApplication, onNavigate: @escaping (Int32, Int32) -> Void) {
        guard together == nil else { return }
        together = TvWatchTogether(
            application: application,
            onState: { [weak self] state in
                MainActor.assumeIsolated { self?.state = state }
            },
            onNavigate: { subjectID, episodeID in
                MainActor.assumeIsolated { onNavigate(subjectID.int32Value, episodeID.int32Value) }
            }
        )
    }

    deinit { together?.close() }

    func join(roomName: String, password: String) { together?.join(roomName: roomName, password: password) }

    func cancelJoin() { together?.cancelJoin() }

    func leave() { together?.leave() }

    func setFollowing(_ following: Bool) { together?.setFollowing(following: following) }

    func setForeground(_ foreground: Bool) { together?.setForeground(foreground: foreground) }
}

/// 从「我的」打开的一起看页面.
struct WatchTogetherView: View {
    let model: WatchTogetherModel

    var body: some View {
        SettingsPage(title: model.title, systemImage: "person.2.wave.2.fill", message: model.message) {
            WatchTogetherContent(model: model)
        }
    }
}

/// 播放时的一起看面板.
struct WatchTogetherPanel: View {
    let model: WatchTogetherModel

    var body: some View {
        NavigationStack {
            List { WatchTogetherContent(model: model) }
                .navigationTitle(model.title)
        }
    }
}

private extension WatchTogetherModel {
    var title: String { state?.room?.name ?? "一起看" }

    var message: String {
        guard let room = state?.room else { return "加入房间，和朋友同步观看" }
        if let connectionMessage = room.connectionMessage { return connectionMessage }
        return room.isHost ? "你的播放、暂停、跳转会同步给跟随中的成员" : ""
    }
}

/// 列表的内容: 加入房间, 或显示当前的房间.
private struct WatchTogetherContent: View {
    let model: WatchTogetherModel

    @State private var roomName = ""
    @State private var password = ""
    @State private var isLeavePresented = false

    var body: some View {
        Group {
            if let state = model.state {
                if state.requiresLogin {
                    // 没有可以获得焦点的内容时, 返回键会退出 App
                    ReadOnlyRow { SettingsLabel(title: "登录后才能使用一起看", message: "在「我的」中扫码登录") }
                } else if let room = state.room {
                    roomContent(room)
                } else {
                    joinForm(state)
                }
            }
        }
        .onChange(of: model.state?.lastRoomName, initial: true) { _, name in
            if roomName.isEmpty, let name { roomName = name }
        }
        .onChange(of: model.state?.room == nil) { _, isOutside in
            if !isOutside { password = "" }
        }
    }

    @ViewBuilder
    private func joinForm(_ state: TvTogetherState) -> some View {
        Section {
            TextField("房间名", text: $roomName)
            SecureField("密码", text: $password)
            if state.isJoining {
                Button { model.cancelJoin() } label: {
                    HStack(spacing: 20) {
                        ProgressView()
                        Text("取消加入")
                    }
                }
            } else {
                Button("加入房间") { model.join(roomName: roomName, password: password) }
            }
        } footer: {
            Text(state.error ?? "若房间不存在，将自动创建新房间。")
                .foregroundStyle(state.error == nil ? AnyShapeStyle(.secondary) : AnyShapeStyle(.red))
        }
    }

    @ViewBuilder
    private func roomContent(_ room: TvTogetherRoom) -> some View {
        Section {
            if let playback = room.playback {
                ReadOnlyRow { PlaybackLabel(playback: playback) }
            } else {
                ReadOnlyRow {
                    SettingsLabel(
                        title: room.isHost ? "你是房主" : "房主暂未播放剧集",
                        message: room.isHost ? "进入任意剧集后，跟随中的成员会自动加入观看" : ""
                    )
                }
            }
            if !room.isHost {
                Toggle(isOn: Binding(get: { room.isFollowing }, set: { model.setFollowing($0) })) {
                    SettingsLabel(title: "跟随房主播放", message: "自动进入房主观看的剧集并同步进度")
                }
            }
            Button(room.isHost ? "解散房间" : "离开房间", role: .destructive) { isLeavePresented = true }
                .confirmationDialog(
                    room.isHost ? "确定要为所有成员解散此房间吗？" : "离开房间？",
                    isPresented: $isLeavePresented, titleVisibility: .visible
                ) {
                    Button(room.isHost ? "解散" : "离开", role: .destructive) { model.leave() }
                }
        }
        Section("成员（\(room.members.count)）") {
            ForEach(room.members, id: \.userId) { member in ReadOnlyRow { MemberLabel(member: member) } }
        }
    }
}

/// 只用于显示的一行. 需要获得焦点才能滚动列表, 而只有按钮在获得焦点时才有系统的样式.
private struct ReadOnlyRow<Content: View>: View {
    @ViewBuilder let content: Content

    var body: some View {
        Button {} label: { content }.accessibilityRemoveTraits(.isButton)
    }
}

private struct PlaybackLabel: View {
    let playback: TvTogetherPlayback

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            SettingsLabel(title: playback.subjectName, message: playback.episodeTitle)
            HStack {
                Text(playback.status.text)
                Spacer()
                if playback.durationMillis > 0 {
                    Text("\(playback.positionMillis.timeText) / \(playback.durationMillis.timeText)").monospacedDigit()
                }
            }
            .font(.caption)
            .foregroundStyle(.secondary)
            if playback.durationMillis > 0 {
                ProgressView(value: Double(playback.positionMillis), total: Double(playback.durationMillis))
            }
        }
        .padding(.vertical, 12)
    }
}

private struct MemberLabel: View {
    let member: TvTogetherMember

    var body: some View {
        HStack(spacing: 24) {
            Group {
                if let url = member.avatarUrl {
                    RemoteImage(url: url)
                } else {
                    Image(systemName: "person.fill")
                }
            }
            .frame(width: 64, height: 64)
            .background(.quaternary)
            .clipShape(.circle)
            .accessibilityHidden(true)
            SettingsLabel(title: member.name + (member.isSelf ? "（我）" : ""), message: member.status)
            Spacer()
            if member.isHost { Text("房主").font(.caption).foregroundStyle(.secondary) }
        }
        .opacity(member.isDisconnected ? 0.6 : 1)
    }
}

private extension TvTogetherPlaybackStatus {
    var text: String {
        switch self {
        case .loading: "正在加载"
        case .buffering: "缓冲中"
        case .paused: "已暂停"
        case .playing: "播放中"
        default: name
        }
    }
}

private extension Int64 {
    /// 毫秒数, 例如 `03:25`, `1:03:25`
    var timeText: String {
        let duration = Duration.milliseconds(self)
        return self >= 3_600_000
            ? duration.formatted(.time(pattern: .hourMinuteSecond))
            : duration.formatted(.time(pattern: .minuteSecond(padMinuteToLength: 2)))
    }
}
