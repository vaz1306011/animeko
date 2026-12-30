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
/// 启动参数 `-subjectID <id>` 会直接打开条目详情, 同时有 `-episodeID <id>` 时开始播放. 从 Top Shelf 打开时相同.
struct RootView: View {
    /// 启动参数只在 App 启动时处理一次, 切换账号时跳过
    private static var hasOpenedLaunchArguments = false

    let application: TvApplication
    let app: AppModel

    @State private var tab = AppTab.exploration
    @State private var search: SearchModel
    @State private var schedule: ScheduleModel
    @State private var collection: CollectionModel
    @State private var exploration: ExplorationModel
    @State private var account: AccountModel
    @State private var history: PlaybackHistoryModel
    @State private var together = WatchTogetherModel()
    @State private var path = NavigationPath()
    @State private var isLoginPresented = false
    @Environment(\.scenePhase) private var scenePhase

    init(application: TvApplication, app: AppModel) {
        self.application = application
        self.app = app
        _search = State(initialValue: SearchModel(application: application))
        _schedule = State(initialValue: ScheduleModel(application: application))
        _collection = State(initialValue: CollectionModel(application: application))
        _exploration = State(initialValue: ExplorationModel(application: application))
        _account = State(initialValue: AccountModel(application: application))
        _history = State(initialValue: PlaybackHistoryModel(application: application))
    }

    var body: some View {
        NavigationStack(path: $path) {
            TabView(selection: $tab) {
                SearchView(model: search) { path.append($0) }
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
                AccountView(
                    application: application, app: app, model: account, history: history,
                    isLoginPresented: $isLoginPresented
                ) { path.append($0) }
                    .tabItem { Label("我的", systemImage: "person.crop.circle") }
                    .tag(AppTab.account)
            }
            // 加载时页面中可能没有可以获得焦点的内容, 因此由整个 TabView 处理, 焦点在标签栏时也有效.
            // 搜索页的系统键盘用播放键切换键盘, 因此由搜索结果自己处理.
            // 从播放记录播放时由播放界面处理.
            .onPlayPauseCommand(perform: tab == .search || history.playing != nil ? nil : refresh)
            .navigationDestination(for: SubjectRoute.self) { route in
                SubjectDetailsView(application: application, route: route, isLoggedIn: account.user != nil)
                    .id(route)
            }
        }
        .environment(together)
        .task {
            together.start(application: application) { subjectID, episodeID in
                open(SubjectLink(subjectID: subjectID, episodeID: episodeID))
            }
            exploration.start()
            account.start()
            openLaunchArguments()
        }
        .onOpenURL { url in
            if let link = SubjectLink(url: url) { open(link) }
        }
        .onChange(of: scenePhase) { _, phase in
            together.setForeground(phase != .background)
            guard phase == .active else { return }
            application.syncPlayHistory()
            // 页面没有重新出现, 但日期可能已经变化
            if tab == .schedule { schedule.load() }
        }
    }

    /// 遥控器的播放键刷新当前分页.
    private func refresh() {
        switch tab {
        case .exploration: exploration.refresh()
        case .schedule: schedule.refresh()
        case .collection: collection.refresh()
        case .account: history.refresh()
        case .search: break
        }
    }

    private func openLaunchArguments() {
        guard !Self.hasOpenedLaunchArguments else { return }
        Self.hasOpenedLaunchArguments = true
        let subjectID = Int32(clamping: UserDefaults.standard.integer(forKey: "subjectID"))
        let episodeID = Int32(clamping: UserDefaults.standard.integer(forKey: "episodeID"))
        guard subjectID != 0 else { return }
        open(SubjectLink(subjectID: subjectID, episodeID: episodeID == 0 ? nil : episodeID))
    }

    private func open(_ link: SubjectLink) {
        // 分页中的全屏界面不会随 path 关闭, 会挡住新的页面. 不使用动画, 使新的页面可以立即打开播放界面
        var transaction = Transaction()
        transaction.disablesAnimations = true
        withTransaction(transaction) {
            history.playing = nil
            isLoginPresented = false
        }
        path = NavigationPath([
            SubjectRoute(id: link.subjectID, name: "", imageURL: "", playEpisodeID: link.episodeID, linkID: UUID())
        ])
    }
}

private enum AppTab {
    case search, exploration, schedule, collection, account
}

struct SubjectRoute: Hashable, Identifiable {
    let id: Int32
    /// 详情加载完成前显示
    let name: String
    let imageURL: String
    /// 详情加载完成后自动播放的剧集
    let playEpisodeID: Int32?
    /// 从链接打开时每次不同, 使重复打开同一个链接也会重新进入页面
    let linkID: UUID?

    init(id: Int32, name: String, imageURL: String, playEpisodeID: Int32? = nil, linkID: UUID? = nil) {
        self.id = id
        self.name = name
        self.imageURL = imageURL
        self.playEpisodeID = playEpisodeID
        self.linkID = linkID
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
