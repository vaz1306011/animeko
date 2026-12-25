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
final class CollectionModel {
    private(set) var type: TvCollectionType = .doing
    private(set) var page: TvSubjectPage?
    private(set) var counts: TvCollectionCounts?

    @ObservationIgnored
    private let application: TvApplication
    @ObservationIgnored
    private var pager: TvSubjectPager?
    @ObservationIgnored
    private var countsObserver: TvCollectionCountsObserver?

    init(application: TvApplication) {
        self.application = application
    }

    func start() {
        guard pager == nil else { return }
        select(type)
        countsObserver = TvCollectionCountsObserver(application: application) { [weak self] counts in
            MainActor.assumeIsolated { self?.counts = counts }
        }
    }

    func select(_ type: TvCollectionType) {
        guard pager == nil || type != self.type else { return }
        self.type = type
        pager?.close()
        page = nil
        pager = TvSubjectCatalog(application: application).collection(type: type) { [weak self] page in
            MainActor.assumeIsolated { self?.page = page }
        }
    }

    func loadMore() { pager?.loadMore() }

    func retry() { pager?.retry() }
}

/// 用户的收藏, 按收藏状态分类.
struct CollectionView: View {
    let model: CollectionModel
    let isLoggedIn: Bool

    private static let types: [TvCollectionType] = [.dropped, .wish, .doing, .onHold, .done]

    var body: some View {
        if isLoggedIn {
            ScrollView {
                VStack(spacing: 40) {
                    Picker("收藏", selection: Binding(get: { model.type }, set: { model.select($0) })) {
                        ForEach(Self.types, id: \.self) { type in
                            Text(label(type)).tag(type)
                        }
                    }
                    .pickerStyle(.segmented)
                    if let page = model.page, page.items.isEmpty, !page.isLoading, page.error == nil {
                        Text("没有\(model.type.label)的条目").foregroundStyle(.secondary).padding(40)
                    } else {
                        SubjectGrid(page: model.page, loadMore: model.loadMore, retry: model.retry)
                    }
                }
                .padding(.vertical, 40)
            }
            .scrollClipDisabled()
            .onAppear { model.start() }
        } else {
            Text("在「我的」登录后可以查看追番")
                .foregroundStyle(.secondary)
                .frame(maxWidth: .infinity, maxHeight: .infinity)
        }
    }

    private func label(_ type: TvCollectionType) -> String {
        guard let counts = model.counts else { return type.label }
        return "\(type.label) \(counts.get(type: type))"
    }
}
