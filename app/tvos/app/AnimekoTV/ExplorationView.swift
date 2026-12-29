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
    private(set) var followed: TvSubjectPage?
    private(set) var trending: TvSubjectPage?
    private var isRefreshingFollowed = false

    var isRefreshing: Bool { isRefreshingFollowed || trending?.isRefreshingItems == true }

    @ObservationIgnored
    private let application: TvApplication
    @ObservationIgnored
    private var followedPager: TvSubjectPager?
    @ObservationIgnored
    private var trendingPager: TvSubjectPager?

    init(application: TvApplication) {
        self.application = application
    }

    func start() {
        guard trendingPager == nil else { return }
        trendingPager = TvSubjectCatalog(application: application).trending { [weak self] page in
            MainActor.assumeIsolated { self?.trending = page }
        }
        loadFollowed()
    }

    /// 重新加载所有栏目, 完成前保留之前的内容.
    func refresh() {
        guard let trendingPager, !isRefreshing else { return }
        application.syncPlayHistory()
        trendingPager.refresh()
        isRefreshingFollowed = true
        loadFollowed()
    }

    /// 「继续观看」只在开始观察时从服务器更新, 因此刷新时需要重新创建.
    private func loadFollowed() {
        followedPager?.close()
        followedPager = TvSubjectCatalog(application: application).followed { [weak self] page in
            MainActor.assumeIsolated {
                guard let self else { return }
                if !page.isLoading { self.isRefreshingFollowed = false }
                // 重新创建后加载失败时没有任何条目, 保留之前的内容
                if page.error == nil || !page.items.isEmpty { self.followed = page }
            }
        }
    }

    func onTrendingItemShown(_ subjectID: Int32) { trendingPager?.onItemShown(subjectId: subjectID) }

    func retryTrending() { trendingPager?.retry() }
}

struct ExplorationView: View {
    let model: ExplorationModel
    let isLoggedIn: Bool

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 56) {
                if isLoggedIn, let followed = model.followed, !followed.items.isEmpty {
                    SubjectRow(title: "继续观看") {
                        ForEach(followed.items, id: \.id) { subject in
                            SubjectCard(subject: subject, caption: subject.progressText)
                                .onAppear { followed.items.prefetchCovers(after: subject) }
                        }
                    }
                }
                VStack(alignment: .leading, spacing: 32) {
                    Text("热门").font(.title3).bold()
                    SubjectGrid(page: model.trending, onItemShown: model.onTrendingItemShown, retry: model.retryTrending)
                }
            }
            .padding(.vertical, 40)
        }
        .scrollClipDisabled()
        .refreshStatus(isRefreshing: model.isRefreshing, error: model.trending?.error)
    }
}
