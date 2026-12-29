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
final class SubjectDetailsModel {
    private(set) var details: TvSubjectDetails?
    /// 返回此页面时会重新加载, 完成前保留之前的内容, 否则焦点会丢失
    private(set) var relatedSubjects: [TvRelatedSubject] = []
    var error: TvLoadError?
    private(set) var isRefreshing = false

    @ObservationIgnored
    private var loader: TvSubjectDetailsLoader?

    func start(application: TvApplication, subjectID: Int32) {
        guard loader == nil else { return }
        error = nil
        loader = TvSubjectDetailsLoader(
            application: application,
            subjectId: subjectID,
            // 加载失败后仍会更新本机的内容, 因此不清除错误
            onUpdate: { [weak self] details in
                MainActor.assumeIsolated {
                    self?.details = details
                    self?.isRefreshing = details.isRefreshing
                }
            },
            onRelatedSubjects: { [weak self] subjects in
                MainActor.assumeIsolated { self?.relatedSubjects = subjects }
            },
            onError: { [weak self] error in
                MainActor.assumeIsolated {
                    self?.error = error
                    self?.isRefreshing = false
                }
            }
        )
    }

    func close() {
        loader?.close()
        loader = nil
    }

    func retry() {
        error = nil
        loader?.retry()
    }

    /// 从服务器重新加载, 完成前保留之前的内容.
    func refresh() {
        guard let loader, !isRefreshing else { return }
        error = nil
        isRefreshing = details != nil
        loader.refresh()
    }

    func setCollectionType(_ type: TvCollectionType) {
        loader?.setCollectionType(type: type)
    }

    func setWatched(_ episode: TvEpisode, _ isWatched: Bool) {
        loader?.setEpisodeWatched(episodeId: episode.id, isWatched: isWatched)
    }
}

struct SubjectDetailsView: View {
    let application: TvApplication
    let route: SubjectRoute
    let isLoggedIn: Bool

    @State private var model = SubjectDetailsModel()
    @State private var playing: EpisodeRoute?

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 56) {
                header
                if let details = model.details {
                    EpisodeRow(details: details, isLoggedIn: isLoggedIn, play: play, setWatched: model.setWatched)
                    if !model.relatedSubjects.isEmpty {
                        SubjectRow(title: "关联条目") {
                            ForEach(model.relatedSubjects, id: \.subject.id) { related in
                                SubjectCard(subject: related.subject, caption: related.relation?.label)
                            }
                        }
                    }
                }
            }
            .padding(.vertical, 40)
        }
        .scrollClipDisabled()
        .background { backdrop }
        // 失败时由下面的 alert 提示
        .refreshStatus(isRefreshing: model.isRefreshing, error: nil)
        // 播放时, 播放键由播放界面处理
        .onPlayPauseCommand(perform: playing == nil ? { model.refresh() } : nil)
        .fullScreenCover(item: $playing) { route in
            EpisodePlayerView(application: application, route: route, episodes: model.details?.episodes ?? [])
        }
        .onAppear { model.start(application: application, subjectID: route.id) }
        .onDisappear { model.close() }
        .onChange(of: model.details != nil) { _, isLoaded in
            if isLoaded, let episodeID = route.playEpisodeID {
                playing = EpisodeRoute(subjectID: route.id, episodeID: episodeID)
            }
        }
        .alert(
            model.error?.message ?? "",
            isPresented: Binding(
                // 没有详情时直接显示在页面中
                get: { model.error != nil && model.details != nil },
                set: { if !$0 { model.error = nil } }
            )
        ) {
            Button("好") {}
        }
    }

    private var header: some View {
        HStack(alignment: .top, spacing: 60) {
            RemoteImage(url: model.details?.subject.imageUrl ?? route.imageURL, maxPixelLength: 1080)
                .frame(width: 380, height: 540)
                .clipShape(.rect(cornerRadius: 20))
            VStack(alignment: .leading, spacing: 24) {
                Text(model.details?.subject.name ?? route.name).font(.title2).bold()
                if let details = model.details {
                    Text(subtitle(details)).font(.callout).foregroundStyle(.secondary)
                    Text(details.tags.joined(separator: " · ")).font(.caption).foregroundStyle(.secondary)
                    actions(details)
                    Text(details.summary).font(.callout).lineLimit(8)
                } else {
                    LoadStatusView(isLoading: true, error: model.error, retry: model.retry)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        // 包含封面和右侧的空白处, 从任何一集都能向上移动到按钮
        .focusSection()
    }

    private func actions(_ details: TvSubjectDetails) -> some View {
        let episode = details.episodes.first { $0.id == details.nextEpisodeId }
        return HStack(spacing: 32) {
            Button {
                if let episode { play(episode) } else { model.refresh() }
            } label: {
                Label(playText(details, episode), systemImage: episode == nil ? "arrow.clockwise" : "play.fill")
            }
            // 不能停用, 否则页面上方可能没有可以获得焦点的内容, 打开时会滚动到下方
            .opacity(episode == nil ? 0.6 : 1)
            if isLoggedIn {
                Menu {
                    Picker("收藏", selection: Binding(
                        get: { details.collectionType },
                        set: { model.setCollectionType($0) }
                    )) {
                        ForEach(TvCollectionType.selectable, id: \.self) { type in
                            Text(type.label).tag(type)
                        }
                    }
                } label: {
                    Label(
                        details.collectionType == .notCollected ? "收藏" : details.collectionType.label,
                        systemImage: details.collectionType == .notCollected ? "star" : "star.fill"
                    )
                }
            }
        }
    }

    private func playText(_ details: TvSubjectDetails, _ episode: TvEpisode?) -> String {
        guard let episode else { return details.unplayableText ?? "" }
        return details.caughtUpText ?? "\(episode.isInProgress ? "继续观看" : "播放") 第 \(episode.sort) 话"
    }

    @ViewBuilder
    private var backdrop: some View {
        if let url = model.details?.backdropUrl {
            RemoteImage(url: url, maxPixelLength: 3840)
                .overlay(.background.opacity(0.75))
                .ignoresSafeArea()
        }
    }

    private func play(_ episode: TvEpisode) {
        playing = EpisodeRoute(subjectID: route.id, episodeID: episode.id)
    }

    private func subtitle(_ details: TvSubjectDetails) -> String {
        [
            details.originalName == details.subject.name ? "" : details.originalName,
            details.airDate,
            details.score.isEmpty ? "" : "评分 \(details.score)",
        ].filter { !$0.isEmpty }.joined(separator: "  ·  ")
    }
}

/// 横向的剧集列表, 首次显示时滚动到继续观看的一集.
private struct EpisodeRow: View {
    let details: TvSubjectDetails
    let isLoggedIn: Bool
    let play: (TvEpisode) -> Void
    let setWatched: (TvEpisode, Bool) -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 32) {
            Text("选集").font(.title3).bold()
            ScrollViewReader { proxy in
                ScrollView(.horizontal) {
                    LazyHStack(alignment: .top, spacing: 48) {
                        ForEach(details.episodes, id: \.id) { episode in
                            EpisodeCard(episode: episode, fallbackImageURL: details.backdropUrl) { play(episode) }
                                .contextMenu { menu(episode) }
                        }
                    }
                }
                .scrollClipDisabled()
                .onAppear { proxy.scrollTo(details.nextEpisodeId, anchor: .leading) }
            }
        }
        .focusSection()
    }

    @ViewBuilder
    private func menu(_ episode: TvEpisode) -> some View {
        if isLoggedIn {
            if details.collectionType == .notCollected {
                Button("收藏后才能标记看过") {}.disabled(true)
            } else {
                Button(
                    episode.isWatched ? "取消看过" : "标记为看过",
                    systemImage: episode.isWatched ? "arrow.uturn.backward" : "checkmark"
                ) {
                    setWatched(episode, !episode.isWatched)
                }
            }
        }
    }
}

private struct EpisodeCard: View {
    private static let width: CGFloat = 400

    let episode: TvEpisode
    let fallbackImageURL: String?
    let action: () -> Void

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            Button(action: action) {
                RemoteImage(url: episode.imageUrl ?? fallbackImageURL ?? "")
                    .frame(width: Self.width, height: Self.width * 9 / 16)
                    .overlay(alignment: .topTrailing) {
                        if episode.isWatched {
                            Image(systemName: "checkmark.circle.fill").padding(16).shadow(radius: 4)
                        }
                    }
                    .overlay(alignment: .bottom) {
                        if episode.progress > 0 { ProgressBar(progress: episode.progress) }
                    }
                    .clipped()
                    .accessibilityLabel("第 \(episode.sort) 话")
            }
            .buttonStyle(.card)
            VStack(alignment: .leading, spacing: 4) {
                Text("第 \(episode.sort) 话\(episode.isUpcoming ? "（未播出）" : "")")
                Text(episode.name).foregroundStyle(.secondary).lineLimit(1)
            }
            .font(.caption)
            .frame(width: Self.width, alignment: .leading)
        }
        .opacity(episode.isUpcoming ? 0.5 : 1)
    }
}
