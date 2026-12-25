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

/// 分页的名称和顺序与 Android TV 版相同.
///
/// 启动参数 `-subjectID <id>` 会直接打开条目详情, 同时有 `-episodeID <id>` 时直接播放.
struct RootView: View {
    /// 启动参数只在 App 启动时处理一次, 切换账号时跳过
    private static var hasOpenedLaunchArguments = false

    let application: TvApplication
    let app: AppModel

    @State private var tab = AppTab.exploration
    @State private var schedule: ScheduleModel
    @State private var collection: CollectionModel
    @State private var exploration: ExplorationModel
    @State private var account: AccountModel
    @State private var path: [SubjectRoute] = []
    @State private var launchEpisode: EpisodeRoute?
    @Environment(\.scenePhase) private var scenePhase

    init(application: TvApplication, app: AppModel) {
        self.application = application
        self.app = app
        _schedule = State(initialValue: ScheduleModel(application: application))
        _collection = State(initialValue: CollectionModel(application: application))
        _exploration = State(initialValue: ExplorationModel(application: application))
        _account = State(initialValue: AccountModel(application: application))
    }

    var body: some View {
        NavigationStack(path: $path) {
            TabView(selection: $tab) {
                SearchView(application: application)
                    .tabItem { Label("搜索", systemImage: "magnifyingglass") }
                    .tag(AppTab.search)
                ExplorationView(model: exploration, isLoggedIn: account.user != nil)
                    .tabItem { Label("探索", systemImage: "safari") }
                    .tag(AppTab.exploration)
                ScheduleView(model: schedule)
                    .tabItem { Label("时间表", systemImage: "calendar") }
                    .tag(AppTab.schedule)
                CollectionView(model: collection, isLoggedIn: account.user != nil)
                    .tabItem { Label("追番", systemImage: "star") }
                    .tag(AppTab.collection)
                AccountView(application: application, app: app, model: account)
                    .tabItem { Label("我的", systemImage: "person.crop.circle") }
                    .tag(AppTab.account)
            }
            .navigationDestination(for: SubjectRoute.self) { route in
                SubjectDetailsView(application: application, route: route, isLoggedIn: account.user != nil)
            }
        }
        .fullScreenCover(item: $launchEpisode) { route in
            EpisodePlayerView(application: application, route: route, episodes: [])
        }
        .task {
            exploration.start()
            account.start()
            openLaunchArguments()
        }
        .onChange(of: scenePhase) { _, phase in
            if phase == .active { application.syncPlayHistory() }
        }
    }

    private func openLaunchArguments() {
        guard !Self.hasOpenedLaunchArguments else { return }
        Self.hasOpenedLaunchArguments = true
        let subjectID = Int32(clamping: UserDefaults.standard.integer(forKey: "subjectID"))
        let episodeID = Int32(clamping: UserDefaults.standard.integer(forKey: "episodeID"))
        guard subjectID != 0 else { return }
        if episodeID != 0 {
            launchEpisode = EpisodeRoute(subjectID: subjectID, episodeID: episodeID)
        } else {
            path = [SubjectRoute(id: subjectID, name: "", imageURL: "")]
        }
    }
}

private enum AppTab {
    case search, exploration, schedule, collection, account
}

struct SubjectRoute: Hashable {
    let id: Int32
    /// 详情加载完成前显示
    let name: String
    let imageURL: String

    init(id: Int32, name: String, imageURL: String) {
        self.id = id
        self.name = name
        self.imageURL = imageURL
    }

    init(_ subject: TvSubject) {
        self.init(id: subject.id, name: subject.name, imageURL: subject.imageUrl)
    }
}

struct EpisodeRoute: Hashable, Identifiable {
    let subjectID: Int32
    let episodeID: Int32

    var id: Int32 { episodeID }
}
