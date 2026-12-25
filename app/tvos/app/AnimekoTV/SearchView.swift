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
final class SearchModel {
    private(set) var page: TvSubjectPage?

    @ObservationIgnored
    private let application: TvApplication
    @ObservationIgnored
    private var pager: TvSubjectPager?
    @ObservationIgnored
    private var keywords = ""

    init(application: TvApplication) {
        self.application = application
    }

    func search(_ text: String) {
        let newKeywords = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard newKeywords != keywords else { return }
        keywords = newKeywords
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

    func loadMore() { pager?.loadMore() }

    func retry() { pager?.retry() }
}

struct SearchView: View {
    @State private var model: SearchModel
    @State private var text = ""

    init(application: TvApplication) {
        _model = State(initialValue: SearchModel(application: application))
    }

    var body: some View {
        ScrollView {
            if let page = model.page {
                if page.items.isEmpty, !page.isLoading, page.error == nil {
                    Text("没有找到相关条目").foregroundStyle(.secondary).padding(40)
                } else {
                    SubjectGrid(page: page, loadMore: model.loadMore, retry: model.retry)
                        .padding(.vertical, 40)
                }
            }
        }
        .scrollClipDisabled()
        .searchable(text: $text, prompt: "搜索番剧")
        .task(id: text) {
            // 停止输入后才搜索
            try? await Task.sleep(for: .milliseconds(500))
            if !Task.isCancelled { model.search(text) }
        }
    }
}
