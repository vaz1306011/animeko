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
final class ScheduleModel {
    private(set) var days: [TvScheduleDay] = []
    private(set) var error: TvLoadError?
    private(set) var isRefreshing = false

    @ObservationIgnored
    private let application: TvApplication
    @ObservationIgnored
    private var loader: TvScheduleLoader?

    init(application: TvApplication) {
        self.application = application
    }

    /// 每次显示和 App 回到前台时调用, 日期变化后会重新加载, 完成前保留之前的内容.
    func load() {
        error = nil
        if loader == nil {
            loader = TvScheduleLoader(application: application) { [weak self] days, error in
                MainActor.assumeIsolated {
                    if let days { self?.days = days }
                    self?.error = error
                    self?.isRefreshing = false
                }
            }
        }
        if loader?.load() == true { isRefreshing = !days.isEmpty }
    }

    /// 重新加载, 完成前保留之前的内容.
    func refresh() {
        guard let loader, !isRefreshing else { return }
        error = nil
        isRefreshing = !days.isEmpty
        loader.refresh()
    }
}

/// 前后一周的新番时间表, 每天一列.
struct ScheduleView: View {
    let model: ScheduleModel

    var body: some View {
        Group {
            if model.days.isEmpty {
                LoadStatusView(isLoading: true, error: model.error, retry: model.load)
            } else {
                ScrollViewReader { proxy in
                    ScrollView(.horizontal) {
                        LazyHStack(alignment: .top, spacing: 48) {
                            ForEach(model.days, id: \.offset) { day in
                                ScheduleDayColumn(day: day).id(day.offset)
                            }
                        }
                    }
                    .scrollClipDisabled()
                    .onAppear { proxy.scrollTo(Int32(0), anchor: .leading) }
                }
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .refreshStatus(isRefreshing: model.isRefreshing, error: model.error)
        .onAppear { model.load() }
    }
}

private struct ScheduleDayColumn: View {
    let day: TvScheduleDay

    var body: some View {
        VStack(alignment: .leading, spacing: 24) {
            HStack(spacing: 16) {
                Text("\(day.month)/\(day.day)").font(.title3).bold()
                Text(weekday).foregroundStyle(day.offset == 0 ? .primary : .secondary)
            }
            Divider()
            ScrollView {
                LazyVStack(spacing: 24) {
                    ForEach(day.items, id: \.episodeId) { ScheduleItemRow(item: $0) }
                    if day.items.isEmpty {
                        Text("没有新番").font(.caption).foregroundStyle(.secondary)
                    }
                }
                .padding(.vertical, 16)
            }
            .scrollClipDisabled()
        }
        .frame(width: 520)
        .focusSection()
    }

    private var weekday: String {
        let name = ["一", "二", "三", "四", "五", "六", "日"][Int(day.weekday) - 1]
        if day.offset == 0 { return "今天" }
        // 今天所在的一周从星期一开始
        let todayWeekday = (Int(day.weekday) - 1 - Int(day.offset) % 7 + 7) % 7
        let position = todayWeekday + Int(day.offset)
        return (position < 0 ? "上周" : position > 6 ? "下周" : "周") + name
    }
}

private struct ScheduleItemRow: View {
    let item: TvScheduleItem

    var body: some View {
        NavigationLink(value: SubjectRoute(item.subject)) {
            HStack(spacing: 20) {
                RemoteImage(url: item.subject.imageUrl)
                    .frame(width: 100, height: 140)
                    .clipped()
                VStack(alignment: .leading, spacing: 8) {
                    Text(item.time ?? "时间未定").font(.caption2).foregroundStyle(.secondary)
                    Text(item.subject.name).font(.caption).lineLimit(2)
                    Text("第 \(item.episodeSort) 话  \(item.episodeName)")
                        .font(.caption2).foregroundStyle(.secondary).lineLimit(1)
                }
                Spacer(minLength: 0)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
        }
        .buttonStyle(.card)
    }
}
