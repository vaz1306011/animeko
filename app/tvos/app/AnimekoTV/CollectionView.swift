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
    /// 打开过的分类. 切换分类后保留, 使切换回来时可以从之前的位置继续浏览
    private(set) var lists: [CollectionList] = []
    private(set) var counts: TvCollectionCounts?

    @ObservationIgnored
    private let application: TvApplication
    @ObservationIgnored
    private var countsObserver: TvCollectionCountsObserver?

    /// 当前分类的条目, 没有登录时为 nil
    var current: CollectionList? { lists.first { $0.type == type } }

    init(application: TvApplication) {
        self.application = application
    }

    func start() {
        guard lists.isEmpty else { return }
        select(type)
        observeCounts()
    }

    /// 重新加载当前分类和各分类的数量, 完成前保留之前的内容. 没有登录时不做任何事.
    func refresh() {
        guard let current, current.page?.isRefreshing != true else { return }
        current.refresh()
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
        self.type = type
        if current == nil {
            lists.append(CollectionList(application: application, type: type))
        }
    }
}

/// 一个分类中的条目.
@MainActor
@Observable
final class CollectionList: Identifiable {
    let type: TvCollectionType
    private(set) var page: TvSubjectPage?
    /// 每次请求回到顶部时增加
    private(set) var scrollToTopRequests = 0

    @ObservationIgnored
    private var pager: TvSubjectPager?

    init(application: TvApplication, type: TvCollectionType) {
        self.type = type
        pager = TvSubjectCatalog(application: application).collection(type: type) { [weak self] page in
            MainActor.assumeIsolated { self?.page = page }
        }
    }

    func refresh() { pager?.refresh() }

    func scrollToTop() { scrollToTopRequests += 1 }

    func onItemShown(_ subjectID: Int32) { pager?.onItemShown(subjectId: subjectID) }

    func retry() { pager?.retry() }
}

/// 用户的收藏, 按收藏状态分类.
struct CollectionView: View {
    let model: CollectionModel
    let isLoggedIn: Bool

    @FocusState private var isTypePickerFocused: Bool
    @FocusState private var isListFocused: Bool

    private static let types: [TvCollectionType] = [.dropped, .wish, .doing, .onHold, .done]

    /// 隐藏标签栏后, 内容向上移动的距离
    private static let tabBarHeight: CGFloat = 130

    var body: some View {
        if isLoggedIn {
            // 分类固定在列表上方, 从列表返回到分类时不需要滚动, 因此列表保持在原来的位置
            VStack(spacing: 0) {
                Picker("收藏", selection: Binding(get: { model.type }, set: { model.select($0) })) {
                    ForEach(Self.types, id: \.self) { type in
                        Text(label(type)).tag(type)
                    }
                }
                .pickerStyle(.segmented)
                .focused($isTypePickerFocused)
                // 移动焦点时已经切换分类, 因此按下时总是当前分类
                .onTapGesture { model.current?.scrollToTop() }
                .padding(.top, 40)
                // 标签栏隐藏时, 滚动区域会延伸到屏幕顶部. 分类必须在它上方才能获得焦点
                .zIndex(1)
                // 每个分类有自己的滚动位置. 切换时两个分类重叠在一起淡入淡出
                ZStack(alignment: .top) {
                    ForEach(model.lists) { list in
                        let isSelected = list.type == model.type
                        CollectionListView(list: list)
                            .disabled(!isSelected)
                            .accessibilityHidden(!isSelected)
                            .opacity(isSelected ? 1 : 0)
                            .animation(.easeInOut(duration: 0.2), value: isSelected)
                    }
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
                // 只裁剪上方, 使封面不会显示在分类后面
                .mask { Rectangle().padding([.horizontal, .bottom], -100) }
                .focused($isListFocused)
                // 先返回到分类, 再次按返回键才到标签栏
                .onExitCommand { isTypePickerFocused = true }
            }
            // 浏览列表时隐藏标签栏, 并使用它的空间显示封面
            .toolbar(isListFocused ? .hidden : .automatic, for: .tabBar)
            .padding(.top, isListFocused ? -Self.tabBarHeight : 0)
            .animation(.easeInOut(duration: 0.25), value: isListFocused)
            .refreshStatus(
                isRefreshing: model.current?.page?.isRefreshingItems == true, error: model.current?.page?.error
            )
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

private struct CollectionListView: View {
    let list: CollectionList

    @FocusState private var focusedSubjectID: Int32?
    /// 焦点离开列表后保留, 使焦点回来时仍在同一个条目
    @State private var lastSubjectID: Int32?

    private static let topID = "top"

    var body: some View {
        ScrollViewReader { proxy in
            ScrollView {
                Group {
                    if let page = list.page, page.hasNoResults {
                        Text("没有\(list.type.label)的条目")
                            .foregroundStyle(.secondary)
                            .frame(maxWidth: .infinity)
                            .padding(40)
                    } else {
                        SubjectGrid(page: list.page, onItemShown: list.onItemShown, retry: list.retry, focus: $focusedSubjectID)
                    }
                }
                .padding(.vertical, 40)
                .id(Self.topID)
            }
            .onChange(of: list.scrollToTopRequests) {
                // 之后向下移动时从第一个条目开始
                lastSubjectID = list.page?.items.first?.id
                withAnimation { proxy.scrollTo(Self.topID, anchor: .top) }
            }
        }
        .onChange(of: focusedSubjectID) { previousID, id in
            guard let id else { return }
            // 从分类向下移动时, 系统选择距离最近的条目, 而不是上次的条目
            if previousID == nil, let lastSubjectID, lastSubjectID != id,
               list.page?.items.contains(where: { $0.id == lastSubjectID }) == true {
                focusedSubjectID = lastSubjectID
            } else {
                lastSubjectID = id
            }
        }
    }
}
