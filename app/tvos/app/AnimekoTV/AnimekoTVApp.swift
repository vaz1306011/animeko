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

    var body: some Scene {
        WindowGroup {
            if let application = model.application {
                // 每个账号使用新的界面状态
                RootView(application: application, app: model).id(application.accountId)
            } else {
                ProgressView("正在切换账号")
            }
        }
    }
}

@MainActor
@Observable
final class AppModel {
    /// 正在切换账号时为 nil
    private(set) var application: TvApplication? = TvApplicationKt.startTvApplication()

    @ObservationIgnored
    private let switcher = TvAccountSwitcher()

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
