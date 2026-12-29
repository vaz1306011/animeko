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
    /// 各分类上次加载的条目, 切换分类时先显示它们
    @ObservationIgnored
    private var loadedPages: [TvCollectionType: TvSubjectPage] = [:]
    @ObservationIgnored
    private var nsfwSettings: TvNsfwSettings?

    init(application: TvApplication) {
        self.application = application
    }

    func start() {
        guard pager == nil else { return }
        select(type)
        observeCounts()
        // 保留的条目使用之前的显示方式, 可能包含需要隐藏或模糊的条目
        nsfwSettings = TvNsfwSettings(application: application) { [weak self] _ in
            MainActor.assumeIsolated { self?.loadedPages.removeAll() }
        }
    }

    /// 重新加载当前分类和各分类的数量, 完成前保留之前的内容. 没有登录时不做任何事.
    func refresh() {
        guard let pager, page?.isRefreshing != true else { return }
        pager.refresh()
        observeCounts()
    }

    /// 数量只在开始观察时从服务器加载, 因此刷新时需要重新创建.
    private func observeCounts() {
        countsObserver?.close()
        countsObserver = TvCollectionCountsObserver(application: application) { [weak self] counts in
            MainActor.assumeIsolated { self?.counts = counts }
        }
    }

    func select(_ type: TvCollectionType) {
        guard pager == nil || type != self.type else { return }
        self.type = type
        pager?.close()
        page = loadedPages[type]
        pager = TvSubjectCatalog(application: application).collection(type: type) { [weak self] page in
            MainActor.assumeIsolated { self?.update(page, of: type) }
        }
    }

    private func update(_ page: TvSubjectPage, of type: TvCollectionType) {
        // 还没有读取到条目时, 继续显示上次的条目
        if page.items.isEmpty, page.isLoading, loadedPages[type] != nil { return }
        self.page = page
        if page.items.isEmpty {
            loadedPages[type] = nil
        } else if !page.isRefreshing, page.error == nil {
            loadedPages[type] = page
        }
    }

    func onItemShown(_ subjectID: Int32) { pager?.onItemShown(subjectId: subjectID) }

    func retry() { pager?.retry() }
}

/// 用户的收藏, 按收藏状态分类.
struct CollectionView: View {
    let model: CollectionModel
    let isLoggedIn: Bool

    @FocusState private var isTypePickerFocused: Bool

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
                    .focused($isTypePickerFocused)
                    // 切换时两个分类的内容重叠在一起淡入淡出
                    ZStack(alignment: .top) {
                        VStack {
                            if let page = model.page, page.hasNoResults {
                                Text("没有\(model.type.label)的条目").foregroundStyle(.secondary).padding(40)
                            } else {
                                SubjectGrid(page: model.page, onItemShown: model.onItemShown, retry: model.retry)
                            }
                        }
                        .id(model.type)
                        .transition(.opacity)
                    }
                    .animation(.easeInOut(duration: 0.2), value: model.type)
                    // 先返回到分类, 再次按返回键才到标签栏
                    .onExitCommand { isTypePickerFocused = true }
                }
                .padding(.vertical, 40)
            }
            .scrollClipDisabled()
            .refreshStatus(isRefreshing: model.page?.isRefreshingItems == true, error: model.page?.error)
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
