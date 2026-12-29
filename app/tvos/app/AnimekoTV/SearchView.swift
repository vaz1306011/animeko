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
import UIKit

@MainActor
@Observable
final class SearchModel {
    private(set) var page: TvSubjectPage?
    private(set) var isRefreshing = false
    private(set) var refreshError: TvLoadError?

    @ObservationIgnored
    private let application: TvApplication
    @ObservationIgnored
    private var pager: TvSubjectPager?
    /// 刷新成功后替换 `pager`
    @ObservationIgnored
    private var refreshingPager: TvSubjectPager?
    @ObservationIgnored
    private var keywords = ""

    init(application: TvApplication) {
        self.application = application
    }

    func search(_ text: String) {
        let newKeywords = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard newKeywords != keywords else { return }
        keywords = newKeywords
        cancelRefresh()
        pager?.close()
        pager = nil
        page = nil
        guard !newKeywords.isEmpty else { return }
        pager = TvSubjectCatalog(application: application).search(keywords: newKeywords) { [weak self] page in
            MainActor.assumeIsolated {
                // 关闭旧的列表后不会再收到它的回调
                self?.page = page
            }
        }
    }

    func onItemShown(_ subjectID: Int32) { pager?.onItemShown(subjectId: subjectID) }

    func retry() { pager?.retry() }

    /// 重新搜索当前的关键词, 成功前保留之前的结果.
    ///
    /// 上游的搜索不支持 `TvSubjectPager.refresh`, 因此重新创建.
    func refresh() {
        guard let page, !page.items.isEmpty, !isRefreshing else { return }
        isRefreshing = true
        refreshError = nil
        refreshingPager = TvSubjectCatalog(application: application).search(keywords: keywords) { [weak self] page in
            MainActor.assumeIsolated { self?.updateRefreshed(page) }
        }
    }

    private func updateRefreshed(_ page: TvSubjectPage) {
        if isRefreshing {
            if page.items.isEmpty {
                if page.isLoading { return }
                if let error = page.error {
                    refreshError = error
                    cancelRefresh()
                    return
                }
            }
            pager?.close()
            pager = refreshingPager
            refreshingPager = nil
            isRefreshing = false
        }
        self.page = page
    }

    private func cancelRefresh() {
        refreshingPager?.close()
        refreshingPager = nil
        isRefreshing = false
    }
}

struct SearchView: View {
    let model: SearchModel
    let open: (SubjectRoute) -> Void

    var body: some View {
        SearchController(model: model, open: open)
            .ignoresSafeArea()
            .refreshStatus(isRefreshing: model.isRefreshing, error: model.refreshError)
    }
}

/// 系统的搜索框和键盘.
///
/// 在 tvOS 上, SwiftUI 的 `searchable` 会在每次输入后立即确认正在组字的内容, 注音等输入法因此无法选字,
/// 所以直接使用 `UISearchController`.
private struct SearchController: UIViewControllerRepresentable {
    let model: SearchModel
    let open: (SubjectRoute) -> Void

    func makeCoordinator() -> Coordinator { Coordinator(model: model) }

    func makeUIViewController(context: Context) -> UISearchContainerViewController {
        let results = UIHostingController(rootView: SearchResults(model: model, open: open))
        let controller = UISearchController(searchResultsController: results)
        controller.searchResultsUpdater = context.coordinator
        controller.searchBar.placeholder = "搜索番剧"
        return UISearchContainerViewController(searchController: controller)
    }

    func updateUIViewController(_ controller: UISearchContainerViewController, context: Context) {}

    static func dismantleUIViewController(_ controller: UISearchContainerViewController, coordinator: Coordinator) {
        coordinator.cancel()
    }

    @MainActor
    final class Coordinator: NSObject, UISearchResultsUpdating {
        private let model: SearchModel
        private var text = ""
        private var pending: Task<Void, Never>?

        init(model: SearchModel) {
            self.model = model
        }

        func updateSearchResults(for searchController: UISearchController) {
            // 焦点变化时也会调用
            let newText = searchController.searchBar.text ?? ""
            guard newText != text else { return }
            text = newText
            pending?.cancel()
            pending = Task { [model] in
                // 停止输入后才搜索
                try? await Task.sleep(for: .milliseconds(500))
                if !Task.isCancelled { model.search(newText) }
            }
        }

        func cancel() { pending?.cancel() }
    }
}

private struct SearchResults: View {
    let model: SearchModel
    let open: (SubjectRoute) -> Void

    var body: some View {
        ScrollView {
            if let page = model.page {
                if page.hasNoResults {
                    Text("没有找到相关条目").foregroundStyle(.secondary).padding(40)
                } else {
                    SubjectGrid(page: page, onItemShown: model.onItemShown, retry: model.retry, open: open)
                        .padding(.vertical, 40)
                }
            }
        }
        .scrollClipDisabled()
        // 只在焦点位于搜索结果时有效, 不影响系统键盘
        .onPlayPauseCommand { model.refresh() }
    }
}
