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
final class ExplorationModel {
    private(set) var histories: [TvPlayHistory] = []
    private(set) var followed: TvSubjectPage?
    private(set) var trending: TvSubjectPage?

    @ObservationIgnored
    private let application: TvApplication
    @ObservationIgnored
    private var historyObserver: TvPlayHistoryObserver?
    @ObservationIgnored
    private var followedPager: TvSubjectPager?
    @ObservationIgnored
    private var trendingPager: TvSubjectPager?

    init(application: TvApplication) {
        self.application = application
    }

    func start() {
        guard historyObserver == nil else { return }
        historyObserver = TvPlayHistoryObserver(application: application) { [weak self] histories in
            MainActor.assumeIsolated { self?.histories = histories }
        }
        let catalog = TvSubjectCatalog(application: application)
        trendingPager = catalog.trending { [weak self] page in
            MainActor.assumeIsolated { self?.trending = page }
        }
        followedPager = catalog.followed { [weak self] page in
            MainActor.assumeIsolated { self?.followed = page }
        }
    }

    func loadMoreTrending() { trendingPager?.loadMore() }

    func retryTrending() { trendingPager?.retry() }
}

struct ExplorationView: View {
    let model: ExplorationModel
    let isLoggedIn: Bool

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 56) {
                if !model.histories.isEmpty {
                    SubjectRow(title: "继续观看") {
                        ForEach(model.histories, id: \.subject.id) { history in
                            SubjectCard(
                                subject: history.subject,
                                caption: "第 \(history.episodeSort) 话",
                                progress: history.progress
                            )
                        }
                    }
                }
                if isLoggedIn, let followed = model.followed, !followed.items.isEmpty {
                    SubjectRow(title: "在看") {
                        ForEach(followed.items, id: \.id) { SubjectCard(subject: $0) }
                    }
                }
                VStack(alignment: .leading, spacing: 32) {
                    Text("热门").font(.title3).bold()
                    SubjectGrid(page: model.trending, loadMore: model.loadMoreTrending, retry: model.retryTrending)
                }
            }
            .padding(.vertical, 40)
        }
        .scrollClipDisabled()
    }
}

/// 一行可以横向滚动的条目.
private struct SubjectRow<Content: View>: View {
    let title: String
    @ViewBuilder let content: Content

    var body: some View {
        VStack(alignment: .leading, spacing: 32) {
            Text(title).font(.title3).bold()
            ScrollView(.horizontal) {
                LazyHStack(alignment: .top, spacing: 48) { content }
            }
            .scrollClipDisabled()
        }
        .focusSection()
    }
}
