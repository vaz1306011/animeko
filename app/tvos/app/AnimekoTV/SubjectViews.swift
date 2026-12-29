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

extension TvLoadError {
    var message: String {
        switch self {
        case .network: "网络连接失败，请检查网络"
        case .serviceUnavailable: "服务器暂时不可用，请稍后再试"
        case .rateLimited: "请求过于频繁，请稍后再试"
        case .requiresLogin: "需要登录"
        default: "加载失败"
        }
    }
}

extension TvCollectionType {
    static let selectable: [TvCollectionType] = [.wish, .doing, .done, .onHold, .dropped, .notCollected]

    var label: String {
        switch self {
        case .wish: "想看"
        case .doing: "在看"
        case .done: "看过"
        case .onHold: "搁置"
        case .dropped: "抛弃"
        default: "未收藏"
        }
    }
}

extension TvSubjectRelation {
    var label: String {
        switch self {
        case .sequel: "续集"
        case .prequel: "前传"
        case .derived: "衍生"
        case .special: "番外篇"
        case .mainStory: "主线故事"
        case .compilation: "总集篇"
        default: name
        }
    }
}

extension TvSubjectPage {
    /// 已经加载完成, 但没有任何条目
    var hasNoResults: Bool { items.isEmpty && !isLoading && error == nil }

    /// 正在刷新已经显示的条目. 没有条目时由 `LoadStatusView` 显示加载状态.
    var isRefreshingItems: Bool { isRefreshing && !items.isEmpty }
}

extension View {
    /// 刷新时在右上角显示提示, 刷新失败时短暂显示原因.
    func refreshStatus(isRefreshing: Bool, error: TvLoadError?) -> some View {
        modifier(RefreshStatusModifier(isRefreshing: isRefreshing, error: error))
    }
}

private struct RefreshStatusModifier: ViewModifier {
    let isRefreshing: Bool
    let error: TvLoadError?

    @State private var failureMessage: String?

    func body(content: Content) -> some View {
        content
            .overlay(alignment: .topTrailing) {
                if isRefreshing || failureMessage != nil {
                    HStack(spacing: 16) {
                        if isRefreshing { ProgressView() }
                        Text(isRefreshing ? "正在刷新" : failureMessage ?? "").font(.caption)
                    }
                    .padding(.horizontal, 32)
                    .padding(.vertical, 16)
                    .background(.regularMaterial, in: .capsule)
                    .transition(.opacity)
                }
            }
            .animation(.default, value: isRefreshing)
            .animation(.default, value: failureMessage)
            .onChange(of: isRefreshing) { _, isRefreshing in
                failureMessage = isRefreshing ? nil : error?.message
            }
            .task(id: failureMessage) {
                guard failureMessage != nil else { return }
                try? await Task.sleep(for: .seconds(4))
                if !Task.isCancelled { failureMessage = nil }
            }
    }
}

struct ProgressBar: View {
    let progress: Float

    var body: some View {
        GeometryReader { geometry in
            ZStack(alignment: .leading) {
                Rectangle().fill(.black.opacity(0.5))
                Rectangle().fill(.white).frame(width: geometry.size.width * CGFloat(progress))
            }
        }
        .frame(height: 8)
    }
}

/// 条目封面和名称, 选择后打开详情.
struct SubjectCard: View {
    static let width: CGFloat = 250

    let subject: TvSubject
    var caption: String?
    /// 不在 `NavigationStack` 的视图层级中时, 用于打开详情
    var open: ((SubjectRoute) -> Void)?

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            Group {
                if let open {
                    Button { open(SubjectRoute(subject)) } label: { cover }
                } else {
                    NavigationLink(value: SubjectRoute(subject)) { cover }
                }
            }
            .buttonStyle(.card)
            VStack(alignment: .leading, spacing: 4) {
                Text(subject.name).lineLimit(1)
                if let caption {
                    Text(caption).foregroundStyle(.secondary).lineLimit(1)
                }
            }
            .font(.caption)
            .frame(width: Self.width, alignment: .leading)
        }
    }

    private var cover: some View {
        RemoteImage(url: subject.imageUrl, isBlurred: subject.isImageBlurred)
            .frame(width: Self.width, height: Self.width * 1.42)
            .clipped()
            .accessibilityLabel(subject.name)
    }
}

extension [TvSubject] {
    /// 条目显示时预先加载之后约 5 行的封面, 使滚动时不会先显示占位背景.
    @MainActor
    func prefetchCovers(after subject: TvSubject) {
        guard let index = firstIndex(where: { $0.id == subject.id }) else { return }
        RemoteImageLoader.shared.prefetch(self[(index + 1)...].prefix(30).map(\.imageUrl))
    }
}

/// 带标题的横向条目列表.
struct SubjectRow<Content: View>: View {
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

/// 自动加载下一页的条目网格.
struct SubjectGrid: View {
    let page: TvSubjectPage?
    /// 条目显示时以它的 ID 调用, 见 `TvSubjectPager.onItemShown`
    let onItemShown: (Int32) -> Void
    let retry: () -> Void
    /// 见 `SubjectCard.open`
    var open: ((SubjectRoute) -> Void)?
    /// 获得焦点的条目的 ID
    var focus: FocusState<Int32?>.Binding?

    private let columns = [GridItem(.adaptive(minimum: SubjectCard.width), spacing: 48, alignment: .top)]

    var body: some View {
        let items = page?.items ?? []
        VStack(spacing: 40) {
            LazyVGrid(columns: columns, spacing: 48) {
                ForEach(items, id: \.id) { subject in
                    SubjectCard(subject: subject, open: open)
                        .subjectFocus(focus, id: subject.id)
                        .onAppear {
                            onItemShown(subject.id)
                            items.prefetchCovers(after: subject)
                        }
                }
            }
            LoadStatusView(isLoading: page?.isLoading ?? true, error: page?.error, retry: retry)
        }
        .focusSection()
    }
}

private extension View {
    @ViewBuilder
    func subjectFocus(_ binding: FocusState<Int32?>.Binding?, id: Int32) -> some View {
        if let binding { focused(binding, equals: id) } else { self }
    }
}

struct LoadStatusView: View {
    let isLoading: Bool
    let error: TvLoadError?
    let retry: () -> Void

    var body: some View {
        if let error {
            VStack(spacing: 24) {
                Text(error.message)
                Button("重试", action: retry)
            }
            .frame(maxWidth: .infinity)
            .padding(40)
            // 从上方任何一列都能向下移动到按钮
            .focusSection()
        } else if isLoading {
            ProgressView().frame(maxWidth: .infinity).padding(40)
        }
    }
}
