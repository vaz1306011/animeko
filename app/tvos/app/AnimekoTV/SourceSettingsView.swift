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
final class SourceSettingsModel {
    private(set) var state: TvSourceSettingsState?

    @ObservationIgnored
    private var settings: TvSourceSettings?

    var waitOptions: [Int32] { settings?.waitOptions.map(\.int32Value) ?? [] }

    func start(application: TvApplication) {
        guard settings == nil else { return }
        settings = TvSourceSettings(application: application) { [weak self] state in
            MainActor.assumeIsolated { self?.state = state }
        }
    }

    deinit { settings?.close() }

    func toggle(_ option: TvSourceOption) {
        guard let state else { return }
        settings?.setEnabled(option: option, enabled: !state.isEnabled(option: option))
    }

    func setWaitSeconds(_ seconds: Int32) { settings?.setWaitSeconds(seconds: seconds) }

    func choices(_ preference: TvSourcePreference) -> [TvPreferenceChoice] {
        settings?.choices(preference: preference) ?? []
    }

    /// 选择的排在最后, 再次选择时取消. 全部取消后为任意.
    func toggle(_ choice: TvPreferenceChoice, in preference: TvSourcePreference) {
        var ids = selectedIDs(preference)
        if let index = ids.firstIndex(of: choice.id) { ids.remove(at: index) } else { ids.append(choice.id) }
        settings?.setPreference(preference: preference, ids: ids.isEmpty ? nil : ids)
    }

    func moveToFirst(_ choice: TvPreferenceChoice, in preference: TvSourcePreference) {
        let others = selectedIDs(preference).filter { $0 != choice.id }
        settings?.setPreference(preference: preference, ids: [choice.id] + others)
    }

    func selectedIDs(_ preference: TvSourcePreference) -> [String] {
        state?.selected(preference: preference)?.map(\.id) ?? []
    }

    func toggle(_ source: TvSource) { settings?.setSourceEnabled(source: source, enabled: !source.enabled) }

    func toggle(_ subscription: TvSourceSubscription) {
        settings?.setSubscriptionEnabled(subscription: subscription, enabled: !subscription.enabled)
    }

    func remove(_ subscription: TvSourceSubscription) { settings?.removeSubscription(subscription: subscription) }

    func isValidSubscription(_ url: String) -> Bool { settings?.isValidSubscriptionUrl(url: url) ?? false }

    func addSubscription(_ url: String) { settings?.addSubscription(url: url) }

    func updateSubscriptions() { settings?.updateSubscriptions() }
}

/// 设置页中的数据源, 订阅和自动选源的设置.
struct SourceSettingsView: View {
    let model: SourceSettingsModel

    var body: some View {
        SettingsPage(title: "数据源", systemImage: "antenna.radiowaves.left.and.right") {
            if let state = model.state {
                Section("自动选源") { selection(state) }
                Section("管理") {
                    NavigationLink { SubscriptionsView(model: model) } label: {
                        SettingsValueLabel(title: "订阅", value: "\(state.subscriptions.count) 个")
                    }
                    NavigationLink { SourcesView(model: model) } label: {
                        SettingsValueLabel(
                            title: "数据源",
                            value: "已启用 \(state.sources.filter(\.enabled).count) / \(state.sources.count)"
                        )
                    }
                }
            }
        }
    }

    @ViewBuilder
    private func selection(_ state: TvSourceSettingsState) -> some View {
        ForEach([TvSourcePreference.subtitleLanguage, .resolution], id: \.self) { preference in
            NavigationLink { PreferenceEditor(preference: preference, model: model) } label: {
                SettingsValueLabel(
                    title: preference.title,
                    value: state.selected(preference: preference)?.map(\.name).joined(separator: "、") ?? "任意"
                )
            }
        }
        toggle(state, .fastSelect, title: "快速选源", message: "找到合适的资源就开始播放，不等待所有数据源")
        SettingsPicker(
            title: "等待优先数据源的时间", systemImage: "timer",
            options: model.waitOptions, selection: state.waitSeconds, text: \.waitText,
            onSelect: model.setWaitSeconds
        )
        .disabled(!state.isEnabled(option: .fastSelect))
        toggle(state, .allowNoSubtitle, title: "使用没有字幕的资源", message: "包括没有识别到字幕的资源")
        toggle(state, .enableLastSelected, title: "启用上次选择的数据源", message: "再次播放同一部番剧时使用，即使它已停用")
    }

    private func toggle(
        _ state: TvSourceSettingsState, _ option: TvSourceOption, title: String, message: String
    ) -> some View {
        Toggle(isOn: Binding(get: { state.isEnabled(option: option) }, set: { _ in model.toggle(option) })) {
            SettingsLabel(title: title, message: message)
        }
    }
}

private struct SubscriptionsView: View {
    let model: SourceSettingsModel

    @State private var selected: TvSourceSubscription?
    @State private var isAdding = false
    @State private var newURL = ""
    @State private var isInvalidPresented = false

    var body: some View {
        SettingsPage(title: "订阅", systemImage: "link", message: "每个订阅提供一组数据源，并定期更新") {
            if let state = model.state {
                Section {
                    ForEach(state.subscriptions, id: \.id) { subscription in
                        Button { selected = subscription } label: {
                            SettingsValueLabel(
                                title: subscription.name, message: subscription.message,
                                value: subscription.enabled ? "打开" : "关闭"
                            )
                        }
                    }
                }
                Section {
                    Button("添加订阅") {
                        newURL = ""
                        isAdding = true
                    }
                    // 更新时不停用按钮, 否则会丢失焦点
                    Button(state.isUpdating ? "正在更新…" : "更新所有订阅") {
                        if !state.isUpdating { model.updateSubscriptions() }
                    }
                }
            }
        }
        .alert("添加订阅", isPresented: $isAdding) {
            TextField("https://", text: $newURL).keyboardType(.asciiCapable)
            Button("添加") {
                if model.isValidSubscription(newURL) {
                    model.addSubscription(newURL)
                } else {
                    isInvalidPresented = true
                }
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("只添加信任的订阅。可以用 iPhone 的键盘输入或粘贴链接。")
        }
        .alert("链接无效", isPresented: $isInvalidPresented) {
            Button("好") {}
        }
        .confirmationDialog(
            selected?.name ?? "",
            isPresented: Binding(get: { selected != nil }, set: { if !$0 { selected = nil } }),
            titleVisibility: .visible,
            presenting: selected
        ) { subscription in
            Button(subscription.enabled ? "停用" : "启用") { model.toggle(subscription) }
            Button("删除订阅和其中的数据源", role: .destructive) { model.remove(subscription) }
        } message: { subscription in
            Text(subscription.url)
        }
    }
}

private struct SourcesView: View {
    let model: SourceSettingsModel

    var body: some View {
        SettingsPage(
            title: "数据源", systemImage: "antenna.radiowaves.left.and.right", message: "停用后不再从中查找视频"
        ) {
            if let sources = model.state?.sources {
                if sources.isEmpty {
                    Text("没有数据源，请添加或更新订阅").foregroundStyle(.secondary)
                }
                ForEach(sources, id: \.id) { source in
                    Toggle(isOn: Binding(get: { source.enabled }, set: { _ in model.toggle(source) })) {
                        SettingsLabel(title: source.name, message: source.summary)
                    }
                }
            }
        }
    }
}

/// 选择偏好和优先顺序. 选项的位置固定, 用序号表示顺序, 因此选择后焦点不会移动.
private struct PreferenceEditor: View {
    let preference: TvSourcePreference
    let model: SourceSettingsModel

    var body: some View {
        let selected = model.selectedIDs(preference)
        SettingsPage(
            title: preference.title, systemImage: preference.systemImage,
            message: "按选择的先后决定优先顺序\n长按可以设为首选\n全部取消时为任意"
        ) {
            ForEach(model.choices(preference), id: \.id) { choice in
                Button { model.toggle(choice, in: preference) } label: {
                    SettingsValueLabel(
                        title: choice.name,
                        value: selected.firstIndex(of: choice.id).map { "第 \($0 + 1) 优先" } ?? "不使用"
                    )
                }
                .contextMenu {
                    Button("设为首选") { model.moveToFirst(choice, in: preference) }
                }
            }
        }
    }
}

private extension TvSourcePreference {
    var title: String {
        switch self {
        case .subtitleLanguage: "字幕语言"
        case .resolution: "清晰度"
        default: name
        }
    }

    var systemImage: String {
        switch self {
        case .subtitleLanguage: "captions.bubble"
        default: "sparkles.tv"
        }
    }
}

private extension TvSourceSubscription {
    var message: String {
        let count = sourceCount == 0 ? "没有可以在 Apple TV 上使用的数据源" : "\(sourceCount) 个可用的数据源"
        return hasError ? "更新失败 · \(count)" : count
    }
}

private extension Int32 {
    var waitText: String {
        switch self {
        case 0: "不等待"
        case ..<0: "一直等待"
        default: "\(self) 秒"
        }
    }
}
