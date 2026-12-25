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

    func close() {
        settings?.close()
        settings = nil
    }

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
    let application: TvApplication

    @State private var model = SourceSettingsModel()
    @State private var editingPreference: TvSourcePreference?
    @State private var selectedSubscription: TvSourceSubscription?
    @State private var isAddingSubscription = false
    @State private var newSubscription = ""
    @State private var isInvalidSubscriptionPresented = false

    var body: some View {
        ScrollView {
            if let state = model.state {
                VStack(alignment: .leading, spacing: 24) {
                    selection(state)
                    subscriptions(state)
                    sources(state)
                }
                .frame(width: 1100)
                .padding(40)
                .frame(maxWidth: .infinity)
            }
        }
        .onAppear { model.start(application: application) }
        .onDisappear { model.close() }
        .sheet(item: $editingPreference) { PreferenceEditor(preference: $0, model: model) }
        .alert("添加订阅", isPresented: $isAddingSubscription) {
            TextField("https://", text: $newSubscription).keyboardType(.asciiCapable)
            Button("添加") {
                if model.isValidSubscription(newSubscription) {
                    model.addSubscription(newSubscription)
                } else {
                    isInvalidSubscriptionPresented = true
                }
            }
            Button("取消", role: .cancel) {}
        } message: {
            Text("只添加信任的订阅。可以用 iPhone 的键盘输入或粘贴链接。")
        }
        .alert("链接无效", isPresented: $isInvalidSubscriptionPresented) {
            Button("好") {}
        }
        .confirmationDialog(
            selectedSubscription?.name ?? "",
            isPresented: Binding(get: { selectedSubscription != nil }, set: { if !$0 { selectedSubscription = nil } }),
            titleVisibility: .visible,
            presenting: selectedSubscription
        ) { subscription in
            Button(subscription.enabled ? "停用" : "启用") { model.toggle(subscription) }
            Button("删除订阅和其中的数据源", role: .destructive) { model.remove(subscription) }
        } message: { subscription in
            Text(subscription.url)
        }
    }

    @ViewBuilder
    private func selection(_ state: TvSourceSettingsState) -> some View {
        header("自动选源")
        ForEach(TvSourcePreference.editable, id: \.self) { preference in
            SettingsRow(
                title: preference.title,
                value: state.selected(preference: preference)?.map(\.name).joined(separator: "、") ?? "任意"
            ) { editingPreference = preference }
        }
        SettingsRow(
            title: "快速选源", message: "找到合适的资源就开始播放，不等待所有数据源",
            isOn: state.isEnabled(option: .fastSelect)
        ) { model.toggle(.fastSelect) }
        Menu {
            ForEach(model.waitOptions, id: \.self) { seconds in
                Button { model.setWaitSeconds(seconds) } label: {
                    if seconds == state.waitSeconds {
                        Label(seconds.waitText, systemImage: "checkmark")
                    } else {
                        Text(seconds.waitText)
                    }
                }
            }
        } label: {
            LabeledContent("等待优先数据源的时间", value: state.waitSeconds.waitText).padding(.vertical, 8)
        }
        .disabled(!state.isEnabled(option: .fastSelect))
        SettingsRow(
            title: "使用没有字幕的资源", message: "包括没有识别到字幕的资源",
            isOn: state.isEnabled(option: .allowNoSubtitle)
        ) { model.toggle(.allowNoSubtitle) }
    }

    @ViewBuilder
    private func subscriptions(_ state: TvSourceSettingsState) -> some View {
        header("订阅")
        ForEach(state.subscriptions, id: \.id) { subscription in
            SettingsRow(
                title: subscription.name, message: subscription.message, isOn: subscription.enabled
            ) { selectedSubscription = subscription }
        }
        HStack(spacing: 24) {
            Button("添加订阅") {
                newSubscription = ""
                isAddingSubscription = true
            }
            // 更新时不停用按钮, 否则会丢失焦点
            Button(state.isUpdating ? "正在更新…" : "更新所有订阅") {
                if !state.isUpdating { model.updateSubscriptions() }
            }
        }
        .focusSection()
    }

    @ViewBuilder
    private func sources(_ state: TvSourceSettingsState) -> some View {
        header("数据源")
        if state.sources.isEmpty {
            Text("没有数据源，请添加或更新订阅").foregroundStyle(.secondary)
        }
        ForEach(state.sources, id: \.id) { source in
            SettingsRow(title: source.name, message: source.summary, isOn: source.enabled) { model.toggle(source) }
        }
    }

    private func header(_ title: String) -> some View {
        Text(title).font(.headline).foregroundStyle(.secondary).padding(.top, 24)
    }
}

/// 选择偏好和优先顺序. 选项的位置固定, 用序号表示顺序, 因此选择后焦点不会移动.
private struct PreferenceEditor: View {
    let preference: TvSourcePreference
    let model: SourceSettingsModel

    var body: some View {
        let selected = model.selectedIDs(preference)
        ScrollView {
            VStack(spacing: 16) {
                Text(preference.title).font(.title3).bold()
                Text("按选择的先后决定优先顺序，长按可以设为首选。全部取消时为任意。")
                    .font(.caption).foregroundStyle(.secondary)
                ForEach(model.choices(preference), id: \.id) { choice in
                    let index = selected.firstIndex(of: choice.id)
                    SettingsRow(title: choice.name, value: index.map { "第 \($0 + 1) 优先" } ?? "不使用") {
                        model.toggle(choice, in: preference)
                    }
                    .contextMenu {
                        Button("设为首选") { model.moveToFirst(choice, in: preference) }
                    }
                }
            }
            .frame(width: 800)
            .padding(60)
        }
    }
}

extension TvSourcePreference: @retroactive Identifiable {
    public var id: String { name }

    fileprivate static let editable: [TvSourcePreference] = [.subtitleLanguage, .resolution]

    fileprivate var title: String {
        switch self {
        case .subtitleLanguage: "字幕语言"
        case .resolution: "清晰度"
        default: name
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
