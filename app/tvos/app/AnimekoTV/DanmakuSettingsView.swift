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
final class DanmakuSettingsModel {
    private(set) var state: TvDanmakuSettingsState?

    @ObservationIgnored
    private var settings: TvDanmakuSettings?

    func start(application: TvApplication) {
        guard settings == nil else { return }
        settings = TvDanmakuSettings(application: application) { [weak self] state in
            MainActor.assumeIsolated { self?.state = state }
        }
    }

    deinit { settings?.close() }

    func close() {
        settings?.close()
        settings = nil
    }

    func adjust(_ property: TvDanmakuProperty, increase: Bool) {
        settings?.adjust(property: property, increase: increase)
    }

    func toggle(_ option: TvDanmakuOption) {
        guard let state else { return }
        settings?.setEnabled(option: option, enabled: !state.isEnabled(option: option))
    }

    func reset() { settings?.resetConfig() }

    func isValidFilter(_ regex: String) -> Bool { settings?.isValidFilter(regex: regex) ?? false }

    func addFilter(_ regex: String) { settings?.addFilter(regex: regex) }

    func toggle(_ filter: TvDanmakuFilter) { settings?.setFilterEnabled(filter: filter, enabled: !filter.enabled) }

    func remove(_ filter: TvDanmakuFilter) { settings?.removeFilter(filter: filter) }
}

/// 设置页中的弹幕设置, 左侧显示预览.
struct DanmakuSettingsView: View {
    private static let properties: [TvDanmakuProperty] = [
        .fontSize, .opacity, .speed, .density, .displayArea, .strokeWidth, .fontWeight,
    ]
    private static let options: [TvDanmakuOption] = [.floating, .top, .bottom, .color]

    let model: DanmakuSettingsModel

    @State private var isAddingFilter = false
    @State private var newFilter = ""
    @State private var isInvalidFilterPresented = false
    @State private var selectedFilter: TvDanmakuFilter?

    var body: some View {
        if let state = model.state {
            SettingsColumns {
                DanmakuPreviewColumn(title: "弹幕", message: "播放时向下轻扫，也可以在「弹幕」中调整", state: state)
            } content: {
                toggle(.enabled, state)
                Section("样式") {
                    ForEach(Self.properties, id: \.self) { property in
                        NavigationLink { DanmakuPropertyEditor(property: property, model: model) } label: {
                            SettingsValueLabel(
                                title: property.title, value: property.text(state.value(property: property))
                            )
                        }
                    }
                    Button("恢复默认样式", action: model.reset)
                }
                Section("类型") {
                    ForEach(Self.options, id: \.self) { toggle($0, state) }
                }
                Section("屏蔽规则") { filters(state) }
            }
            .alert("添加屏蔽规则", isPresented: $isAddingFilter) {
                TextField("关键词或正则表达式", text: $newFilter)
                Button("添加") {
                    if model.isValidFilter(newFilter) {
                        model.addFilter(newFilter)
                    } else {
                        isInvalidFilterPresented = true
                    }
                }
                Button("取消", role: .cancel) {}
            }
            .alert("正则表达式无效", isPresented: $isInvalidFilterPresented) {
                Button("好") {}
            }
            .confirmationDialog(
                selectedFilter?.regex ?? "",
                isPresented: Binding(get: { selectedFilter != nil }, set: { if !$0 { selectedFilter = nil } }),
                titleVisibility: .visible,
                presenting: selectedFilter
            ) { filter in
                Button(filter.enabled ? "停用" : "启用") { model.toggle(filter) }
                Button("删除", role: .destructive) { model.remove(filter) }
            }
        } else {
            ProgressView().frame(maxWidth: .infinity, maxHeight: .infinity)
        }
    }

    private func toggle(_ option: TvDanmakuOption, _ state: TvDanmakuSettingsState) -> some View {
        Toggle(option.title, isOn: Binding(
            get: { state.isEnabled(option: option) }, set: { _ in model.toggle(option) }
        ))
    }

    @ViewBuilder
    private func filters(_ state: TvDanmakuSettingsState) -> some View {
        toggle(.regexFilter, state)
        ForEach(state.filters, id: \.id) { filter in
            Button { selectedFilter = filter } label: {
                SettingsValueLabel(title: filter.regex, value: filter.enabled ? "打开" : "关闭")
            }
        }
        Button("添加屏蔽规则") {
            newFilter = ""
            isAddingFilter = true
        }
    }
}

/// 逐级调整一项样式, 左侧的预览立即使用新的值.
private struct DanmakuPropertyEditor: View {
    let property: TvDanmakuProperty
    let model: DanmakuSettingsModel

    var body: some View {
        if let state = model.state {
            SettingsColumns {
                DanmakuPreviewColumn(
                    title: property.title, message: property.text(state.value(property: property)), state: state
                )
            } content: {
                Button { model.adjust(property, increase: true) } label: { Text("增大") }
                Button { model.adjust(property, increase: false) } label: { Text("减小") }
            }
        }
    }
}

private struct DanmakuPreviewColumn: View {
    let title: String
    let message: String
    let state: TvDanmakuSettingsState

    var body: some View {
        VStack(spacing: 24) {
            DanmakuPreview(config: state.config)
                .frame(width: 800, height: 450)
                .clipShape(.rect(cornerRadius: 24))
                .opacity(state.isEnabled(option: .enabled) ? 1 : 0.3)
            Text(title).font(.title2).bold()
            Text(message).font(.callout).monospacedDigit().foregroundStyle(.secondary)
        }
    }
}

private enum DanmakuPanelRow: Hashable {
    case match
    case option(TvDanmakuOption)
    case property(TvDanmakuProperty)
}

/// 播放界面的信息面板中的弹幕设置, 调整时可以看到画面上的弹幕.
struct DanmakuSettingsPanel: View {
    let model: DanmakuSettingsModel
    /// 加载到的弹幕数量
    let count: () -> Int32?
    let match: () -> Void

    @FocusState private var focused: DanmakuPanelRow?

    var body: some View {
        if let state = model.state {
            ScrollViewReader { proxy in
                scrollView(state)
                    // 面板位于屏幕底部, 焦点移到未完全显示的一行时, 系统会滚动到末尾, 使这一行离开画面.
                    // 因此禁用系统的滚动, 由这里滚动到焦点所在的一行.
                    .scrollDisabled(true)
                    .onChange(of: focused) { _, row in
                        guard let row else { return }
                        withAnimation { proxy.scrollTo(row, anchor: .center) }
                    }
            }
        }
    }

    private func scrollView(_ state: TvDanmakuSettingsState) -> some View {
        ScrollView {
            HStack(alignment: .top, spacing: 48) {
                column(state, properties: [.fontSize, .opacity, .displayArea, .speed], options: [])
                column(state, properties: [.density, .strokeWidth, .fontWeight], options: [.enabled])
                VStack(spacing: 16) {
                    matchButton
                    column(state, properties: [], options: [.floating, .top, .bottom, .color])
                }
                .focusSection()
            }
            .font(.callout)
            .padding(.horizontal, 40)
            .padding(.vertical, 24)
        }
    }

    private var matchButton: some View {
        Button(action: match) {
            HStack {
                Text("匹配弹幕")
                Spacer()
                if let count = count() { Text("\(count) 条").foregroundStyle(.secondary) }
            }
            .padding(.vertical, 8)
        }
        .focused($focused, equals: .match)
        .id(DanmakuPanelRow.match)
    }

    private func column(
        _ state: TvDanmakuSettingsState, properties: [TvDanmakuProperty], options: [TvDanmakuOption]
    ) -> some View {
        VStack(spacing: 16) {
            ForEach(options, id: \.self) { option in
                DanmakuOptionRow(option: option, state: state, model: model)
                    .focused($focused, equals: .option(option))
                    .id(DanmakuPanelRow.option(option))
            }
            ForEach(properties, id: \.self) { property in
                DanmakuPropertyRow(property: property, state: state, model: model, focused: $focused)
                    .id(DanmakuPanelRow.property(property))
            }
        }
        .frame(maxWidth: .infinity)
        .focusSection()
    }
}

/// 信息面板的「弹幕」分页.
final class DanmakuSettingsPanelController: UIViewController {
    private let content: UIHostingController<DanmakuSettingsPanel>

    init(model: DanmakuSettingsModel, count: @escaping () -> Int32?, match: @escaping () -> Void) {
        content = UIHostingController(rootView: DanmakuSettingsPanel(model: model, count: count, match: match))
        super.init(nibName: nil, bundle: nil)
        title = "弹幕"
        // 系统按最高的分页放置所有分页, 因此与「简介」的高度相同, 使「简介」位于屏幕底部.
        // UIHostingController 作为分页时, 系统会使用全部内容的高度, 因此放在子控制器中.
        preferredContentSize = CGSize(width: 0, height: 250)
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError("init(coder:) has not been implemented") }

    override func viewDidLoad() {
        super.viewDidLoad()
        addChild(content)
        content.view.frame = view.bounds
        content.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        view.addSubview(content.view)
        content.didMove(toParent: self)
    }
}

private struct DanmakuOptionRow: View {
    let option: TvDanmakuOption
    let state: TvDanmakuSettingsState
    let model: DanmakuSettingsModel

    var body: some View {
        let isEnabled = state.isEnabled(option: option)
        Button { model.toggle(option) } label: {
            HStack {
                Text(option.title)
                Spacer()
                Text(isEnabled ? "开" : "关").foregroundStyle(.secondary)
            }
            .padding(.vertical, 8)
        }
        .accessibilityLabel(option.title)
        .accessibilityValue(isEnabled ? "开" : "关")
    }
}

private struct DanmakuPropertyRow: View {
    let property: TvDanmakuProperty
    let state: TvDanmakuSettingsState
    let model: DanmakuSettingsModel
    let focused: FocusState<DanmakuPanelRow?>.Binding

    var body: some View {
        HStack(spacing: 16) {
            Text(property.title).frame(maxWidth: .infinity, alignment: .leading)
            button("minus", label: "减小", increase: false)
            Text(property.text(state.value(property: property)))
                .monospacedDigit()
                .lineLimit(1)
                .frame(width: 130)
            button("plus", label: "增大", increase: true)
        }
        .padding(.leading, 24)
    }

    private func button(_ image: String, label: String, increase: Bool) -> some View {
        Button { model.adjust(property, increase: increase) } label: {
            Image(systemName: image).frame(width: 24, height: 40)
        }
        .focused(focused, equals: .property(property))
        .accessibilityLabel("\(label)\(property.title)")
    }
}

private extension TvDanmakuProperty {
    var title: String {
        switch self {
        case .fontSize: "字号"
        case .opacity: "不透明度"
        case .speed: "速度"
        case .density: "密度"
        case .displayArea: "显示区域"
        case .strokeWidth: "描边"
        case .fontWeight: "字重"
        default: name
        }
    }

    func text(_ value: Int32) -> String {
        switch self {
        case .density: "\(value)/10"
        case .fontWeight: "\(value)"
        // 至少显示一行
        case .displayArea where value == 0: "单行"
        default: "\(value)%"
        }
    }
}

private extension TvDanmakuOption {
    var title: String {
        switch self {
        case .enabled: "显示弹幕"
        case .floating: "滚动弹幕"
        case .top: "顶部弹幕"
        case .bottom: "底部弹幕"
        case .color: "彩色弹幕"
        case .regexFilter: "使用屏蔽规则"
        default: name
        }
    }
}

/// 循环播放示例弹幕. 设置按宽度换算, 因此与全屏播放时的比例相同.
private struct DanmakuPreview: UIViewRepresentable {
    let config: TvDanmakuConfig

    final class Coordinator {
        var timer: Timer?
        var index = 0
    }

    private static let samples = [
        sample("前方高能"),
        sample("这一集的作画太棒了"),
        sample("来了来了", color: 0xFFD302),
        sample("名场面打卡", location: .top),
        sample("这首插曲叫什么名字"),
        sample("哈哈哈哈哈哈", color: 0x89D5FF),
        sample("感谢字幕组", location: .bottom),
        sample("第三次看还是会感动"),
    ]

    private static func sample(
        _ text: String, color: Int32 = 0xFFFFFF, location: TvDanmakuLocation = .floating
    ) -> TvDanmaku {
        TvDanmaku(text: text, color: color, location: location, playTimeMillis: 0)
    }

    func makeCoordinator() -> Coordinator { Coordinator() }

    func makeUIView(context: Context) -> DanmakuHostView {
        let view = DanmakuHostView()
        view.backgroundColor = .darkGray
        view.isPlaying = true
        let coordinator = context.coordinator
        coordinator.timer = .scheduledTimer(withTimeInterval: 0.6, repeats: true) { [weak view] _ in
            MainActor.assumeIsolated {
                // 离开分页后不再绘制
                guard let view, view.window != nil else { return }
                view.add(Self.samples[coordinator.index % Self.samples.count])
                coordinator.index += 1
            }
        }
        return view
    }

    func updateUIView(_ view: DanmakuHostView, context: Context) { view.apply(config) }

    static func dismantleUIView(_ view: DanmakuHostView, coordinator: Coordinator) { coordinator.timer?.invalidate() }
}
