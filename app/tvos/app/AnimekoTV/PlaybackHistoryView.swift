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
final class PlaybackHistoryModel {
    struct Section: Identifiable {
        let title: String
        var items: [TvPlaybackHistoryItem]

        var id: String { title }
    }

    private(set) var sections: [Section] = []
    private(set) var isLoading = true
    /// 正在播放的剧集
    var playing: EpisodeRoute?

    @ObservationIgnored
    private let application: TvApplication
    @ObservationIgnored
    private var observer: TvPlaybackHistoryObserver?

    init(application: TvApplication) {
        self.application = application
    }

    /// 显示时调用, 会从服务器取得其他设备的记录.
    func start() {
        application.syncPlayHistory()
        guard observer == nil else { return }
        observer = TvPlaybackHistoryObserver(application: application) { [weak self] items in
            MainActor.assumeIsolated {
                self?.sections = Self.group(items)
                self?.isLoading = false
            }
        }
    }

    func refresh() { application.syncPlayHistory() }

    func loadImage(_ item: TvPlaybackHistoryItem) {
        observer?.loadImage(subjectId: item.history.subject.id)
    }

    func remove(_ item: TvPlaybackHistoryItem) {
        observer?.remove(episodeId: item.history.episodeId)
    }

    /// `items` 中最近播放的在前, 因此同一组总是相邻.
    private static func group(_ items: [TvPlaybackHistoryItem]) -> [Section] {
        var sections: [Section] = []
        for item in items {
            let calendar = Calendar.current
            let title = calendar.isDateInToday(item.date) ? "今天"
                : calendar.isDateInYesterday(item.date) ? "昨天" : "更早"
            if sections.last?.title == title {
                sections[sections.count - 1].items.append(item)
            } else {
                sections.append(Section(title: title, items: [item]))
            }
        }
        return sections
    }
}

private extension TvPlaybackHistoryItem {
    var date: Date { Date(timeIntervalSince1970: Double(updatedAtMillis) / 1000) }

    /// 今天和昨天的为时间, 更早的为日期, 不是今年时包含年份.
    var dateText: String {
        let calendar = Calendar.current
        let style = Date.FormatStyle(locale: Locale(identifier: "zh_Hans"))
        if calendar.isDateInToday(date) || calendar.isDateInYesterday(date) {
            return date.formatted(style.hour(.twoDigits(amPM: .omitted)).minute(.twoDigits))
        }
        let isThisYear = calendar.isDate(date, equalTo: .now, toGranularity: .year)
        return date.formatted(isThisYear ? style.month().day() : style.year().month().day())
    }
}

/// 播放记录, 按日期分组. 选择后从上次的位置继续播放.
struct PlaybackHistoryView: View {
    let application: TvApplication
    @Bindable var model: PlaybackHistoryModel
    let openSubject: (SubjectRoute) -> Void
    @FocusState.Binding var focusedEpisode: Int32?

    private let columns = Array(
        repeating: GridItem(.fixed(PlaybackHistoryCard.width), spacing: 40, alignment: .top), count: 3
    )

    var body: some View {
        Group {
            if model.sections.isEmpty {
                if !model.isLoading {
                    ContentUnavailableView("没有播放记录", systemImage: "clock", description: Text("播放过的剧集会显示在这里"))
                }
            } else {
                ScrollView {
                    LazyVStack(alignment: .leading, spacing: 56) {
                        ForEach(model.sections) { section in
                            VStack(alignment: .leading, spacing: 32) {
                                Text(section.title).font(.title3).bold()
                                LazyVGrid(columns: columns, alignment: .leading, spacing: 48) {
                                    ForEach(section.items, id: \.history.episodeId, content: card)
                                }
                            }
                            // 一行没有排满时, 也能从空白处的上下方移动到这一组
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .focusSection()
                        }
                    }
                    .padding(.vertical, 40)
                }
                .scrollClipDisabled()
                .mask { scrollMask }
            }
        }
        .frame(maxHeight: .infinity)
        .fullScreenCover(item: $model.playing) { route in
            PlaybackHistoryPlayerView(application: application, route: route)
        }
    }

    /// 没有占满宽度的 ScrollView 不会使标签栏隐藏, 因此内容在标签栏下方淡出. 其他方向留出焦点放大的空间.
    private var scrollMask: some View {
        VStack(spacing: 0) {
            LinearGradient(colors: [.clear, .black], startPoint: .top, endPoint: .bottom).frame(height: 40)
            Color.black
        }
        .padding(.horizontal, -60)
        .ignoresSafeArea(edges: .bottom)
    }

    private func card(_ item: TvPlaybackHistoryItem) -> some View {
        let history = item.history
        return PlaybackHistoryCard(item: item) {
            model.playing = EpisodeRoute(subjectID: history.subject.id, episodeID: history.episodeId)
        }
        .focused($focusedEpisode, equals: history.episodeId)
        .contextMenu {
            Button("查看详情", systemImage: "info.circle") { openSubject(SubjectRoute(history.subject)) }
            Button("删除记录", systemImage: "trash", role: .destructive) { model.remove(item) }
        }
        .onAppear { model.loadImage(item) }
    }
}

private struct PlaybackHistoryCard: View {
    static let width: CGFloat = 360

    let item: TvPlaybackHistoryItem
    let action: () -> Void

    var body: some View {
        let history = item.history
        VStack(alignment: .leading, spacing: 16) {
            Button(action: action) {
                RemoteImage(url: item.imageUrl ?? "", isBlurred: item.isImageBlurred)
                    .frame(width: Self.width, height: Self.width * 9 / 16)
                    .overlay(alignment: .bottom) {
                        if history.progress > 0 { ProgressBar(progress: history.progress) }
                    }
                    .clipped()
                    .accessibilityLabel("\(history.subject.name) 第 \(history.episodeSort) 话")
            }
            .buttonStyle(.card)
            VStack(alignment: .leading, spacing: 4) {
                Text(history.subject.name).lineLimit(1)
                Text("第 \(history.episodeSort) 话 · \(item.dateText)").foregroundStyle(.secondary).lineLimit(1)
            }
            .font(.caption)
            .frame(width: Self.width, alignment: .leading)
        }
    }
}

/// 直接播放一集, 同时加载条目详情, 使播放时可以切换剧集.
private struct PlaybackHistoryPlayerView: View {
    let application: TvApplication
    let route: EpisodeRoute

    @State private var details = SubjectDetailsModel()

    var body: some View {
        EpisodePlayerView(application: application, route: route, episodes: details.details?.episodes ?? [])
            .onAppear { details.start(application: application, subjectID: route.subjectID) }
            .onDisappear { details.close() }
    }
}
