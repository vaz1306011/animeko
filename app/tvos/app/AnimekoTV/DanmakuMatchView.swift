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

/// 自动匹配的弹幕不正确时, 搜索番剧并选择使用哪一集的弹幕.
struct DanmakuMatchView: View {
    let application: TvApplication
    let match: (Int32, Int32, @escaping (TvDanmakuMatchResult) -> Void) -> Void
    let cancel: () -> Void

    @State private var name: String
    @State private var search: SearchModel
    /// 正在选择剧集的番剧. 按返回键总是关闭整个 sheet, 因此剧集列表使用另一个 sheet, 而不是 `NavigationStack`
    @State private var selected: SubjectRoute?
    @Environment(\.dismiss) private var dismiss

    init(
        application: TvApplication,
        subjectName: String,
        match: @escaping (Int32, Int32, @escaping (TvDanmakuMatchResult) -> Void) -> Void,
        cancel: @escaping () -> Void
    ) {
        self.application = application
        self.match = match
        self.cancel = cancel
        _name = State(initialValue: subjectName)
        _search = State(initialValue: SearchModel(application: application))
    }

    var body: some View {
        MatchSheet(title: "匹配弹幕") { subjectList }
            .sheet(item: $selected) { subject in
                MatchSheet(title: subject.name) {
                    DanmakuMatchEpisodeList(
                        application: application, subjectID: subject.id, match: match, cancel: cancel, finish: finish
                    )
                }
            }
            .onAppear { search.search(name) }
            .onDisappear { search.search("") }
    }

    @ViewBuilder
    private var subjectList: some View {
        // 列表中的输入框在编辑后会使用过小的字体, 因此放在列表外
        TextField("番剧名称", text: $name).font(.body).onSubmit { search.search(name) }
        List {
            if let page = search.page {
                ForEach(page.items, id: \.id) { subject in
                    Button { selected = SubjectRoute(subject) } label: {
                        HStack {
                            Text(subject.name).lineLimit(1)
                            Spacer()
                            Image(systemName: "chevron.forward").foregroundStyle(.secondary)
                        }
                    }
                    .onAppear { if subject.id == page.items.last?.id { search.loadMore() } }
                }
                if page.items.isEmpty, !page.isLoading, page.error == nil {
                    Text("没有找到相关条目").foregroundStyle(.secondary)
                }
                LoadStatusView(isLoading: page.isLoading, error: page.error, retry: search.retry)
            }
        }
    }

    private func finish() {
        selected = nil
        dismiss()
    }
}

private struct MatchSheet<Content: View>: View {
    let title: String
    @ViewBuilder let content: Content

    var body: some View {
        VStack(spacing: 24) {
            Text(title).font(.headline).lineLimit(2).multilineTextAlignment(.center)
            // 焦点框比列表宽
            content.scrollClipDisabled()
        }
        .padding([.horizontal, .top], 24)
        // sheet 的尺寸由内容决定, 而列表没有固有尺寸
        .frame(width: 900, height: 760)
    }
}

private struct DanmakuMatchEpisodeList: View {
    let application: TvApplication
    let subjectID: Int32
    let match: (Int32, Int32, @escaping (TvDanmakuMatchResult) -> Void) -> Void
    let cancel: () -> Void
    let finish: () -> Void

    @State private var model = SubjectDetailsModel()
    @State private var matchingID: Int32?
    @State private var failure: String?

    var body: some View {
        List {
            if let details = model.details {
                if details.episodes.isEmpty { Text("还没有剧集").foregroundStyle(.secondary) }
                ForEach(details.episodes, id: \.id) { episode in
                    Button { select(episode) } label: {
                        HStack {
                            Text("第 \(episode.sort) 话  \(episode.name)").lineLimit(1)
                            Spacer()
                            if episode.id == matchingID { ProgressView() }
                        }
                    }
                }
            } else {
                LoadStatusView(isLoading: true, error: model.error, retry: model.retry)
                    // 没有按钮时也需要焦点, 否则收不到返回键
                    .focusable(model.error == nil)
            }
        }
        .onAppear { model.start(application: application, subjectID: subjectID) }
        .onDisappear {
            model.close()
            cancel()
        }
        .alert(failure ?? "", isPresented: Binding(get: { failure != nil }, set: { if !$0 { failure = nil } })) {
            Button("好") {}
        }
    }

    private func select(_ episode: TvEpisode) {
        matchingID = episode.id
        match(subjectID, episode.id) { result in
            matchingID = nil
            switch result {
            case .success: finish()
            case .notFound: failure = "这一集没有弹幕，请选择其他剧集"
            default: failure = "弹幕加载失败，请稍后再试"
            }
        }
    }
}
