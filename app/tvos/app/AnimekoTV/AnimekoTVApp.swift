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

@main
struct AnimekoTVApp: App {
    @State private var model = AppModel()
    @Environment(\.scenePhase) private var scenePhase

    var body: some Scene {
        WindowGroup {
            if let application = model.application {
                // 每个账号使用新的界面状态
                RootView(application: application, app: model).id(application.accountId)
            } else {
                ProgressView("正在切换账号")
            }
        }
        .onChange(of: scenePhase) { _, phase in
            if phase == .background { TopShelfPublisher.scheduleRefresh() }
        }
        .backgroundTask(.appRefresh(TopShelfPublisher.refreshTaskID)) {
            TopShelfPublisher.scheduleRefresh()
            await model.refreshTopShelf()
        }
    }
}

@MainActor
@Observable
final class AppModel {
    /// 正在切换账号时为 nil
    private(set) var application: TvApplication? {
        didSet { topShelf = application.map(TopShelfPublisher.init) }
    }

    /// 系统在后台启动 App 时可能不显示界面, 因此不由界面持有
    @ObservationIgnored
    private var topShelf: TopShelfPublisher?

    @ObservationIgnored
    private let switcher = TvAccountSwitcher()

    init() {
        let application = TvApplicationKt.startTvApplication()
        self.application = application
        topShelf = TopShelfPublisher(application: application)
    }

    func refreshTopShelf() async { await topShelf?.refresh() }

    func switchAccount(to accountID: String) {
        guard let application, application.accountId != accountID else { return }
        self.application = nil
        switcher.switchAccount(application: application, accountId: accountID) { [weak self] application in
            MainActor.assumeIsolated { self?.application = application }
        }
    }

    func removeCurrentAccount() {
        guard let application else { return }
        self.application = nil
        switcher.removeCurrentAccount(application: application) { [weak self] application in
            MainActor.assumeIsolated { self?.application = application }
        }
    }
}
