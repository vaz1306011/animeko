/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

import AnimekoKit
import AVKit
import SwiftUI
import VideoToolbox
import os

private let logger = Logger(subsystem: "org.openani.animeko.tvos", category: "player")

@MainActor
@Observable
final class EpisodePlayerModel {
    private(set) var state: TvEpisodePlaybackState?
    private(set) var speed: Float = 1
    /// 加载完成前为 `nil`
    private(set) var danmakuCount: Int32?
    private(set) var speedOptions: [Float] = []
    /// 本次播放的画质增强档位
    var videoEnhancement = TvVideoEnhancement.off
    /// 没有可以播放的下一集时为 `nil`
    private(set) var nextEpisodeID: Int32?
    /// 播放进度所在的片头或片尾. 在此期间显示控制栏时, 也显示跳过按钮
    private(set) var skipSegment: TvSkipSegment?
    /// 是否用画面上的浮动按钮提示跳过
    private(set) var isSkipPrompted = false {
        didSet {
            // 浮动按钮获得焦点时, 左右键不会快进和快退
            if isSkipPrompted != oldValue { logPlayback("[seek] skip prompt \(isSkipPrompted)") }
            restartSkipTimeout()
        }
    }
    var isTransportBarVisible = false {
        // 缓冲时系统可能重复通知相同的值
        didSet {
            guard isTransportBarVisible != oldValue else { return }
            restartSkipTimeout()
            restorePreviewIfNeeded()
        }
    }
    /// 系统在显示播放控件时隐藏浮动按钮
    var isSkipPromptVisible: Bool { isSkipPrompted && !isTransportBarVisible }
    /// 是否在控制栏上方显示跳过按钮
    var isSkipButtonVisible: Bool { skipSegment != nil && isTransportBarVisible }

    @ObservationIgnored
    private var application: TvApplication?
    @ObservationIgnored
    private var route: EpisodeRoute?
    @ObservationIgnored
    private var player: TvPlayer?
    @ObservationIgnored
    private var playback: TvEpisodePlayback?
    @ObservationIgnored
    private var danmakuLoader: TvDanmakuLoader?
    @ObservationIgnored
    private var danmakuEpisodeID: Int32?
    @ObservationIgnored
    private var skipper: TvOpEdSkipper?
    @ObservationIgnored
    private var skipTimeout: Task<Void, Never>?
    /// 条目封面的 JPEG 数据
    @ObservationIgnored
    private var artwork: Data?
    @ObservationIgnored
    private var artworkTask: Task<Void, Never>?
    @ObservationIgnored
    private var status = TvPlaybackStatus.idle {
        didSet {
            restartNoPictureTimeout()
            restorePreviewIfNeeded()
        }
    }
    /// 增加时重新连接系统播放界面与播放器, 以恢复拖动进度条时的预览
    private(set) var previewRestoreCount = 0
    /// 系统可能已经关闭了拖动进度条时的预览
    @ObservationIgnored
    private var needsPreviewRestore = false
    @ObservationIgnored
    private var previewRestoreTask: Task<Void, Never>?
    /// 当前的视频是否出现过画面
    @ObservationIgnored
    private var hasShownPicture = false
    @ObservationIgnored
    private var noPictureTimeout: Task<Void, Never>?
    /// 最近准备好画面的系统播放界面
    @ObservationIgnored
    private weak var readyController: AVPlayerViewController?
    @ObservationIgnored
    let danmakuView = DanmakuHostView()
    @ObservationIgnored
    let danmakuSettings = DanmakuSettingsModel()

    var avPlayer: AVPlayer? { player?.avPlayer }
    private var hasVideo = false
    /// 播放器已经有视频, 但可能还没有画面
    ///
    /// 换集时等到 `state` 更新才变为 `false`. 如果在处理「下一集」按钮的途中移除系统播放界面, 「简介」面板会留在屏幕上
    var isVideoOpen: Bool { hasVideo || state?.videoState == .loaded }
    /// 系统播放界面已经准备好第一帧画面. 播放器在此之前就可能进入播放状态
    private(set) var isReadyForDisplay = false {
        didSet {
            guard isReadyForDisplay != oldValue else { return }
            logger.notice("ready for display: \(self.isReadyForDisplay)")
            updateDanmakuPicture()
            if isReadyForDisplay { hasShownPicture = true }
            restartNoPictureTimeout()
        }
    }
    /// 系统在后台释放了画面, 返回后还没有重新准备好. 期间显示离开时的画面
    var isPictureHeld = false {
        didSet { updateDanmakuPicture() }
    }
    /// 为 `false` 时显示加载界面
    var isVideoVisible: Bool { (isReadyForDisplay || isPictureHeld) && state?.videoState == .loaded }

    /// 重新连接播放器时视频仍在播放, 只是保留了之前的画面, 因此弹幕继续滚动
    private func updateDanmakuPicture() {
        danmakuView.isPictureVisible = isReadyForDisplay || isPictureHeld
    }

    /// 新的界面可能在移除旧界面之前就准备好, 因此忽略旧界面之后的通知
    func updateReadyForDisplay(_ isReady: Bool, from controller: AVPlayerViewController) {
        if isReady { readyController = controller } else if readyController !== controller { return }
        isReadyForDisplay = isReady
    }

    /// 播放器无法解码视频时不报错, 只播放声音, 因此需要换源.
    ///
    /// 开始播放时, 如果已经知道无法解码, 就立即换源. 播放器没有找到视频时等待 1 秒, 其他情况 8 秒后仍没有画面时换源.
    private func restartNoPictureTimeout() {
        noPictureTimeout?.cancel()
        noPictureTimeout = nil
        guard status == .playing, !hasShownPicture else { return }
        let item = avPlayer?.currentItem
        noPictureTimeout = Task { [weak self] in
            let support = await item?.videoSupport() ?? .unknown
            if !Task.isCancelled, support == .undecodable { self?.reportNoPicture("undecodable video") }
            guard support != .undecodable else { return }
            try? await Task.sleep(for: .seconds(support == .missing ? 1 : 8))
            guard !Task.isCancelled, let self else { return }
            // 不在前台时可能没有画面, 因此重新计时. 等待期间找到视频时也是如此
            guard UIApplication.shared.applicationState == .active, support != .missing || item?.videoTracks.isEmpty == true
            else { return restartNoPictureTimeout() }
            reportNoPicture(support == .missing ? "no video track" : "timeout")
        }
    }

    private func reportNoPicture(_ reason: String) {
        logger.error("playing without picture: \(reason)")
        playback?.reportNoPicture()
    }

    private func handleSlowRead(isOpeningPreviewPending: Bool) {
        // 系统在打开视频时, 以及暂停后拖动进度条时读取预览画面. 其他时候等待的是播放的内容, 与预览无关
        guard !needsPreviewRestore,
              isOpeningPreviewPending || (status == .paused && isTransportBarVisible) else { return }
        logger.notice("slow preview, opening: \(isOpeningPreviewPending)")
        needsPreviewRestore = true
        restorePreviewIfNeeded()
    }

    /// 系统读取一个预览画面超过 2 秒时, 会在这次播放中关闭预览. 重新连接播放器后才会再次显示
    ///
    /// 重新连接时画面会停顿片刻, 并且会收起控制栏和「简介」面板, 因此等到正在播放并且没有显示它们时进行.
    private func restorePreviewIfNeeded() {
        previewRestoreTask?.cancel()
        previewRestoreTask = nil
        guard needsPreviewRestore, status == .playing, !isTransportBarVisible else { return }
        previewRestoreTask = Task { [weak self] in
            // 等待系统的读取超时, 以及控制栏的动画结束
            repeat {
                try? await Task.sleep(for: .seconds(1))
                guard !Task.isCancelled, let self, isVideoVisible, !isPictureHeld else { return }
            } while self?.readyController?.isVideoFocused == false
            guard let self else { return }
            needsPreviewRestore = false
            previewRestoreCount += 1
        }
    }

    func start(application: TvApplication, route: EpisodeRoute) {
        guard playback == nil else { return }
        self.application = application
        self.route = route
        state = nil
        danmakuSettings.start(application: application)
        let player = TvPlayer { [weak self] status, error in
            MainActor.assumeIsolated { self?.update(status, error: error) }
        }
        self.player = player
        danmakuView.player = player.avPlayer
        playback = TvEpisodePlayback(
            application: application, player: player, subjectId: route.subjectID, episodeId: route.episodeID,
            onState: { [weak self] state in
                MainActor.assumeIsolated { self?.update(state) }
            },
            onSpeed: { [weak self] speed, options in
                MainActor.assumeIsolated {
                    self?.speed = speed.floatValue
                    self?.speedOptions = options.map(\.floatValue)
                }
            },
            onNextEpisode: { [weak self] episodeID in
                MainActor.assumeIsolated { self?.nextEpisodeID = episodeID?.int32Value }
            },
            onVideoEnhancement: { [weak self] mode in
                MainActor.assumeIsolated { self?.videoEnhancement = mode }
            },
            onSlowRead: { [weak self] isOpeningPreviewPending in
                MainActor.assumeIsolated {
                    self?.handleSlowRead(isOpeningPreviewPending: isOpeningPreviewPending.boolValue)
                }
            }
        )
    }

    /// 保存进度并停止播放.
    func close() {
        danmakuLoader?.close()
        danmakuLoader = nil
        danmakuEpisodeID = nil
        danmakuSettings.close()
        skipper?.close()
        skipper = nil
        updateSkipSegment(nil)
        noPictureTimeout?.cancel()
        noPictureTimeout = nil
        previewRestoreTask?.cancel()
        previewRestoreTask = nil
        artworkTask?.cancel()
        artworkTask = nil
        artwork = nil
        // 播放器由 TvEpisodePlayback 关闭
        playback?.close()
        playback = nil
        player = nil
    }

    func select(_ option: TvMediaOption) { playback?.selectOption(option: option) }

    func clearManualSource() { playback?.clearManualSource() }

    func switchEpisode(_ episodeID: Int32) { playback?.switchEpisode(episodeId: episodeID) }

    func playNextEpisode() {
        guard let episodeID = nextEpisodeID else { return }
        // 切换完成前再次按下时, 不重复切换到同一集
        nextEpisodeID = nil
        switchEpisode(episodeID)
    }

    func restart() { playback?.restart() }

    func logPlayback(_ message: String) { player?.log(message: message) }

    func selectSpeed(_ speed: Float) { playback?.selectSpeed(speed: speed) }

    func matchDanmaku(subjectID: Int32, episodeID: Int32, onResult: @escaping (TvDanmakuMatchResult) -> Void) {
        danmakuLoader?.match(matchedSubjectId: subjectID, matchedEpisodeId: episodeID) { result in
            MainActor.assumeIsolated { onResult(result) }
        }
    }

    func cancelDanmakuMatch() { danmakuLoader?.cancelMatch() }

    func retry() {
        if let state, state.videoState == .noMedia, state.totalSourceCount == 0, let application, let route {
            // 数据源订阅可能已经下载完, 需要新的查询会话
            close()
            start(
                application: application,
                // 可能已经切换到其他剧集
                route: EpisodeRoute(subjectID: route.subjectID, episodeID: state.episodeId)
            )
        } else {
            playback?.retry()
        }
    }

    func skip() {
        if let skipSegment { skipper?.skip(segment: skipSegment) }
        dismissSkip()
    }

    /// 隐藏浮动按钮. 再次进入片头或片尾时才会重新显示.
    func dismissSkip() {
        if isSkipPrompted { logger.notice("skip prompt hidden") }
        isSkipPrompted = false
    }

    private func updateSkipSegment(_ segment: TvSkipSegment?) {
        skipSegment = segment
        guard let segment else { return dismissSkip() }
        logger.notice("skip prompt: \(segment.startMillis)-\(segment.endMillis) ms")
        isSkipPrompted = true
    }

    /// 浮动按钮显示 5 秒后隐藏
    private func restartSkipTimeout() {
        skipTimeout?.cancel()
        skipTimeout = nil
        guard isSkipPromptVisible else { return }
        skipTimeout = Task { [weak self] in
            try? await Task.sleep(for: .seconds(5))
            if !Task.isCancelled { self?.dismissSkip() }
        }
    }

    private func update(_ state: TvEpisodePlaybackState) {
        if self.state?.videoState != state.videoState {
            logger.notice("""
            episode \(state.episodeId): \(state.videoState.name, privacy: .public), \
            source \(state.selectedOption?.sourceName ?? "-", privacy: .public)
            """)
        }
        self.state = state
        if danmakuEpisodeID != state.episodeId {
            danmakuEpisodeID = state.episodeId
            loadDanmaku(episodeID: state.episodeId)
            observeOpEd(episodeID: state.episodeId)
        }
        updateMetadata(state)
        loadArtwork(state.subjectImageUrl)
    }

    private func update(_ newStatus: TvPlaybackStatus, error: String?) {
        guard status != newStatus else { return }
        if newStatus == .idle || newStatus == .opening {
            hasShownPicture = false
            needsPreviewRestore = false
        }
        status = newStatus
        hasVideo = status != .idle
        danmakuView.isPlaying = status == .playing
        // 加载新视频时先隐藏弹幕, 画面开始播放后由 DanmakuHostView 显示
        if status == .opening { danmakuView.isHidden = true }
        logger.notice("status: \(newStatus.name, privacy: .public)")
        if let error {
            logger.error("player error: \(error, privacy: .public)")
        }
        // 换集和换源会创建新的 AVPlayerItem
        if let state { updateMetadata(state) }
    }

    /// 加载条目封面, 供系统播放界面和 iPhone 的遥控器显示. 播放期间条目不变, 因此只加载一次.
    private func loadArtwork(_ url: String) {
        guard artwork == nil, artworkTask == nil, let url = URL(string: url) else { return }
        artworkTask = Task { [weak self] in
            for attempt in 0..<3 {
                do {
                    try await Task.sleep(for: .seconds(attempt * 5))
                    let data = try await RemoteImageLoader.shared.data(from: url)
                    // 图片可能是系统不支持显示的格式, 并且可能很大
                    guard let image = UIImage(data: data),
                          let thumbnail = await image.byPreparingThumbnail(ofSize: image.size.fitting(600)),
                          let jpeg = thumbnail.jpegData(compressionQuality: 0.85) else {
                        logger.error("artwork cannot be decoded")
                        return
                    }
                    guard !Task.isCancelled, let self else { return }
                    artwork = jpeg
                    if let state { updateMetadata(state) }
                    return
                } catch {
                    if Task.isCancelled { return }
                    logger.error("artwork failed: \(error, privacy: .public)")
                }
            }
        }
    }

    /// 系统播放界面显示的标题和封面
    private func updateMetadata(_ state: TvEpisodePlaybackState) {
        guard let item = avPlayer?.currentItem, !state.subjectName.isEmpty else { return }
        // 已经设置过文字, 并且没有新加载完成的封面
        let hasArtwork = item.externalMetadata.contains { $0.identifier == .commonIdentifierArtwork }
        guard item.externalMetadata.isEmpty || (artwork != nil && !hasArtwork) else { return }
        func metadata(_ identifier: AVMetadataIdentifier, _ value: String) -> AVMetadataItem {
            let item = AVMutableMetadataItem()
            item.identifier = identifier
            item.value = value as NSString
            item.extendedLanguageTag = "und"
            return item
        }
        var items = [
            metadata(.commonIdentifierTitle, state.subjectName),
            metadata(.iTunesMetadataTrackSubTitle, state.episodeTitle),
            // iPhone 的锁定屏幕和遥控器不显示副标题, 而是显示艺术家
            metadata(.commonIdentifierArtist, state.episodeTitle),
        ]
        if !state.summary.isEmpty { items.append(metadata(.commonIdentifierDescription, state.summary)) }
        if let artwork {
            let item = AVMutableMetadataItem()
            item.identifier = .commonIdentifierArtwork
            item.value = artwork as NSData
            item.dataType = kCMMetadataBaseDataType_JPEG as String
            item.extendedLanguageTag = "und"
            items.append(item)
        }
        item.externalMetadata = items
    }

    private func observeOpEd(episodeID: Int32) {
        guard let application, let player, let playback else { return }
        skipper?.close()
        updateSkipSegment(nil)
        skipper = TvOpEdSkipper(
            application: application, player: player, playback: playback, episodeId: episodeID
        ) { [weak self] segment in
            MainActor.assumeIsolated { self?.updateSkipSegment(segment) }
        }
    }

    private func loadDanmaku(episodeID: Int32) {
        guard let application, let route, let player, let playback else { return }
        danmakuLoader?.close()
        danmakuCount = nil
        danmakuView.repopulate([], playTimeMillis: 0)
        danmakuLoader = TvDanmakuLoader(
            application: application,
            player: player,
            playback: playback,
            subjectId: route.subjectID,
            episodeId: episodeID,
            onConfig: { [danmakuView] config in
                MainActor.assumeIsolated { danmakuView.apply(config) }
            },
            onCount: { [weak self] count in
                logger.notice("danmaku count: \(count.intValue)")
                MainActor.assumeIsolated { self?.danmakuCount = count.int32Value }
            },
            onAdd: { [danmakuView] danmaku in
                MainActor.assumeIsolated { danmakuView.add(danmaku) }
            },
            onRepopulate: { [danmakuView] list, playTimeMillis in
                MainActor.assumeIsolated {
                    danmakuView.repopulate(list, playTimeMillis: playTimeMillis.int64Value)
                }
            }
        )
    }
}

private extension TvEpisodePlaybackState {
    var selectedOption: TvMediaOption? { options.first { $0.id == selectedOptionId } }

    var episodeTitle: String {
        episodeSort.isEmpty ? "" : "第 \(episodeSort) 话  \(episodeName)"
    }
}

/// 播放剧集. 画面出现前显示加载进度, 之后使用系统播放界面.
struct EpisodePlayerView: View {
    let application: TvApplication
    let route: EpisodeRoute
    /// 可以在播放时切换的剧集
    let episodes: [TvEpisode]

    private enum Picker: Identifiable {
        case source, episode, danmaku, together
        var id: Self { self }
    }

    @Environment(WatchTogetherModel.self) private var together
    @State private var model = EpisodePlayerModel()
    @State private var picker: Picker?
    /// 换集或换源后很快就能播放时, 只显示黑色背景, 避免加载进度一闪而过
    @State private var showsProgress = true

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            // 打开视频时就创建, 使画面尽早准备好
            if model.isVideoOpen, let player = model.avPlayer {
                SystemPlayerView(
                    player: player,
                    isVisible: model.isVideoVisible,
                    onReadyForDisplayChange: { model.updateReadyForDisplay($0, from: $1) },
                    onPictureHeldChange: { model.isPictureHeld = $0 },
                    previewRestoreCount: model.previewRestoreCount,
                    log: model.logPlayback,
                    danmakuView: model.danmakuView,
                    danmakuSettings: model.danmakuSettings,
                    danmakuCount: { model.danmakuCount },
                    matchDanmaku: { picker = .danmaku },
                    speed: model.speed,
                    speedOptions: model.speedOptions,
                    selectSpeed: model.selectSpeed,
                    videoEnhancement: model.videoEnhancement,
                    selectVideoEnhancement: { model.videoEnhancement = $0 },
                    skipSegment: model.skipSegment,
                    isSkipPrompted: model.isSkipPrompted,
                    isSkipButtonVisible: model.isSkipButtonVisible,
                    skip: model.skip,
                    onTransportBarVisibilityChange: { model.isTransportBarVisible = $0 },
                    selectSource: { picker = .source },
                    selectEpisode: episodes.isEmpty ? nil : { picker = .episode },
                    showTogether: { picker = .together },
                    restart: model.restart,
                    hasNextEpisode: model.nextEpisodeID != nil,
                    playNextEpisode: model.playNextEpisode
                )
                .ignoresSafeArea()
            }
            if !model.isVideoVisible {
                loadingView.background { Color.black.ignoresSafeArea() }
            }
        }
        .sheet(item: $picker) { picker in
            switch picker {
            case .source:
                SourcePickerView(
                    state: model.state, select: model.select, clearManualSource: model.clearManualSource
                )
            case .episode:
                EpisodePickerView(
                    episodes: episodes, currentID: model.state?.episodeId, select: model.switchEpisode
                )
            case .danmaku:
                DanmakuMatchView(
                    application: application,
                    subjectName: model.state?.subjectName ?? "",
                    match: model.matchDanmaku,
                    cancel: model.cancelDanmakuMatch
                )
            case .together:
                WatchTogetherPanel(model: together)
            }
        }
        .task(id: model.isVideoVisible) {
            if model.isVideoVisible {
                showsProgress = false
            } else if !showsProgress {
                try? await Task.sleep(for: .seconds(1))
                if !Task.isCancelled { showsProgress = true }
            }
        }
        // 自动连播到下一集后, 不应为新的一集匹配弹幕
        .onChange(of: model.state?.episodeId) { if picker == .danmaku { picker = nil } }
        // 显示浮动的跳过按钮时, 返回键只隐藏按钮而不退出播放
        .onExitCommand(perform: model.isSkipPromptVisible ? { model.dismissSkip() } : nil)
        .onAppear {
            // 播放时看不到条目列表
            RemoteImageLoader.shared.releaseImages()
            model.start(application: application, route: route)
        }
        .onDisappear { model.close() }
    }

    private var loadingView: some View {
        VStack(spacing: 32) {
            if showsProgress || isFailed {
                if let state = model.state {
                    Text(state.subjectName).font(.title2).bold()
                    Text(state.episodeTitle).foregroundStyle(.secondary)
                }
                if !isFailed { ProgressView() }
                Text(message)
                HStack(spacing: 40) {
                    if isFailed { Button("重试", action: model.retry) }
                    if model.state?.options.isEmpty == false {
                        Button("选择数据源") { picker = .source }
                    }
                    if isFailed, model.nextEpisodeID != nil {
                        Button("下一集", action: model.playNextEpisode)
                    }
                }
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background {
            // 没有按钮时也需要焦点, 否则遥控器的返回键会退出 App.
            // 不能是按钮的上层视图, 否则按钮出现后焦点会丢失, 而不是移到按钮上
            if !isFailed, !showsProgress || model.state?.options.isEmpty != false {
                Color.clear.focusable()
            }
        }
        // 背景始终为黑色. 不能用 foregroundStyle 指定白色文字, 否则按钮获得焦点后, 文字与白色的按钮背景无法区分
        .environment(\.colorScheme, .dark)
    }

    private var isFailed: Bool {
        switch model.state?.videoState {
        case .noMedia, .failed, .episodeError: true
        default: false
        }
    }

    private var message: String {
        guard let state = model.state else { return "正在加载" }
        let source = state.selectedOption?.sourceName ?? ""
        return switch state.videoState {
        case .searching:
            if let manualSource = state.pendingManualSourceName {
                "正在连接 \(manualSource)（手动选择）"
            } else {
                "正在查询数据源 \(state.completedSourceCount)/\(state.totalSourceCount)"
            }
        case .noMedia: "没有找到可以播放的资源"
        case .resolving: "正在连接 \(source)\(state.isManualSourceSelected ? "（手动选择）" : "")"
        case .failed: "\(source) 无法播放，正在尝试其他数据源"
        case .episodeError: "剧集信息加载失败"
        default: "正在加载"
        }
    }
}

/// 系统播放界面, 弹幕位于画面之上, 播放控件之下.
private struct SystemPlayerView: UIViewControllerRepresentable {
    let player: AVPlayer
    let isVisible: Bool
    let onReadyForDisplayChange: (Bool, AVPlayerViewController) -> Void
    let onPictureHeldChange: (Bool) -> Void
    let previewRestoreCount: Int
    let log: (String) -> Void
    let danmakuView: DanmakuHostView
    let danmakuSettings: DanmakuSettingsModel
    let danmakuCount: () -> Int32?
    let matchDanmaku: () -> Void
    let speed: Float
    let speedOptions: [Float]
    let selectSpeed: (Float) -> Void
    let videoEnhancement: TvVideoEnhancement
    let selectVideoEnhancement: (TvVideoEnhancement) -> Void
    let skipSegment: TvSkipSegment?
    let isSkipPrompted: Bool
    let isSkipButtonVisible: Bool
    let skip: () -> Void
    let onTransportBarVisibilityChange: (Bool) -> Void
    let selectSource: () -> Void
    let selectEpisode: (() -> Void)?
    let showTogether: () -> Void
    let restart: () -> Void
    let hasNextEpisode: Bool
    let playNextEpisode: () -> Void

    /// 决定 `menuItems` 的内容
    struct MenuState: Equatable {
        let speed: Float
        let speedOptions: [Float]
        let videoEnhancement: TvVideoEnhancement
        let canSelectEpisode: Bool
    }

    @MainActor
    final class Coordinator: NSObject, @preconcurrency AVPlayerViewControllerDelegate {
        var readyObservation: NSKeyValueObservation?
        var pictureHolder: PictureHolder?
        var seekLogger: SeekLogger?
        let enhancementView = VideoEnhancementView()
        var previewRestoreCount = 0
        /// 设置菜单前为 `nil`
        var menuState: MenuState?
        /// 设置「简介」面板的按钮前为 `nil`
        var hasNextEpisode: Bool?
        var promptedSegment: TvSkipSegment?
        var onTransportBarVisibilityChange: (Bool) -> Void = { _ in }
        var onReadyForDisplayChange: (Bool, AVPlayerViewController) -> Void = { _, _ in }

        func playerViewController(
            _ playerViewController: AVPlayerViewController,
            willTransitionToVisibilityOfTransportBar visible: Bool,
            with coordinator: any AVPlayerViewControllerAnimationCoordinator
        ) {
            logger.notice("transport bar: \(visible)")
            seekLogger?.log("transport bar \(visible)")
            onTransportBarVisibilityChange(visible)
        }

        /// 每次快进, 快退或拖动进度条后, 系统在跳转之前调用
        func playerViewController(
            _ playerViewController: AVPlayerViewController,
            timeToSeekAfterUserNavigatedFrom oldTime: CMTime,
            to targetTime: CMTime
        ) -> CMTime {
            seekLogger?.log("seek \(oldTime.logText) -> \(targetTime.logText)")
            return targetTime
        }

        /// 系统认为目标位置已经准备好
        func playerViewController(
            _ playerViewController: AVPlayerViewController,
            willResumePlaybackAfterUserNavigatedFrom oldTime: CMTime,
            to targetTime: CMTime
        ) {
            seekLogger?.log("resume \(oldTime.logText) -> \(targetTime.logText)")
        }
    }

    func makeCoordinator() -> Coordinator { Coordinator() }

    func makeUIViewController(context: Context) -> PlayerContainerController {
        let container = PlayerContainerController()
        let controller = container.playerController
        controller.player = player
        // 系统的倍速菜单不经过 mediamp, 暂停后继续播放时会失效, 因此使用自己的菜单
        controller.speeds = []
        controller.customInfoViewControllers = [
            DanmakuSettingsPanelController(model: danmakuSettings, count: danmakuCount, match: matchDanmaku),
        ]
        if let overlay = controller.contentOverlayView {
            danmakuView.frame = overlay.bounds
            danmakuView.autoresizingMask = [.flexibleWidth, .flexibleHeight]
            overlay.addSubview(danmakuView)
            context.coordinator.pictureHolder = PictureHolder(
                controller: controller, overlay: overlay, onChange: onPictureHeldChange
            )
            // 位于 PictureHolder 保留的画面之下
            let enhancementView = context.coordinator.enhancementView
            enhancementView.frame = overlay.bounds
            enhancementView.autoresizingMask = [.flexibleWidth, .flexibleHeight]
            overlay.insertSubview(enhancementView, at: 0)
        }
        controller.delegate = context.coordinator
        context.coordinator.seekLogger = SeekLogger(player: player, write: log)
        context.coordinator.previewRestoreCount = previewRestoreCount
        context.coordinator.onReadyForDisplayChange = onReadyForDisplayChange
        context.coordinator.readyObservation = controller.observe(\.isReadyForDisplay, options: .new) {
            [weak coordinator = context.coordinator] controller, _ in
            // 可能在更新界面时通知, 此时不能修改界面的状态
            let isReady = controller.isReadyForDisplay
            DispatchQueue.main.async {
                // 移除界面后观察为 nil
                if coordinator?.readyObservation != nil { onReadyForDisplayChange(isReady, controller) }
            }
        }
        return container
    }

    static func dismantleUIViewController(_ container: PlayerContainerController, coordinator: Coordinator) {
        let controller = container.playerController
        coordinator.readyObservation = nil
        coordinator.seekLogger = nil
        coordinator.enhancementView.setPlayer(nil)
        let onReadyForDisplayChange = coordinator.onReadyForDisplayChange
        let pictureHolder = coordinator.pictureHolder
        coordinator.pictureHolder = nil
        DispatchQueue.main.async {
            onReadyForDisplayChange(false, controller)
            pictureHolder?.removePicture()
        }
    }

    func updateUIViewController(_ container: PlayerContainerController, context: Context) {
        let controller = container.playerController
        // 被加载界面遮住时不能获得焦点
        controller.view.isUserInteractionEnabled = isVisible
        if controller.player !== player { controller.player = player }
        let coordinator = context.coordinator
        coordinator.enhancementView.setPlayer(player)
        coordinator.enhancementView.mode = videoEnhancement
        if coordinator.previewRestoreCount != previewRestoreCount {
            coordinator.previewRestoreCount = previewRestoreCount
            // 更新界面时不能修改界面的状态
            DispatchQueue.main.async { [weak coordinator] in
                coordinator?.seekLogger?.log("reconnect player")
                coordinator?.pictureHolder?.reconnectPlayer()
            }
        }
        // 剧集列表可能在播放开始后才加载完成
        let menuState = MenuState(
            speed: speed, speedOptions: speedOptions, videoEnhancement: videoEnhancement,
            canSelectEpisode: selectEpisode != nil
        )
        if coordinator.menuState != menuState {
            coordinator.menuState = menuState
            controller.transportBarCustomMenuItems = menuItems
        }
        if coordinator.hasNextEpisode != hasNextEpisode {
            coordinator.hasNextEpisode = hasNextEpisode
            controller.infoViewActions = infoViewActions
        }
        coordinator.onTransportBarVisibilityChange = onTransportBarVisibilityChange
        container.updateSkipButton(action: isSkipButtonVisible ? skipSegment.map(skipAction) : nil)
        let promptedSegment = isSkipPrompted ? skipSegment : nil
        guard coordinator.promptedSegment != promptedSegment else { return }
        coordinator.promptedSegment = promptedSegment
        // 系统把 contextualActions 显示为画面上的浮动按钮, 并自动获得焦点. 显示控制栏时会隐藏它们, 由 container 的按钮代替
        controller.contextualActions = promptedSegment.map { [skipAction($0)] } ?? []
    }

    private func skipAction(_ segment: TvSkipSegment) -> UIAction {
        UIAction(
            title: segment.isEnding ? "跳过片尾" : "跳过片头", image: UIImage(systemName: "forward.end.fill")
        ) { _ in skip() }
    }

    /// 「简介」面板中的按钮
    private var infoViewActions: [UIAction] {
        var actions = [
            UIAction(title: "从头开始", image: UIImage(systemName: "play.fill")) { _ in restart() },
        ]
        if hasNextEpisode {
            actions.append(UIAction(title: "下一集", image: UIImage(systemName: "forward.end.fill")) { _ in
                playNextEpisode()
            })
        }
        return actions
    }

    private var menuItems: [UIMenuElement] {
        var items: [UIMenuElement] = [
            UIAction(title: "数据源", image: UIImage(systemName: "antenna.radiowaves.left.and.right")) { _ in
                selectSource()
            },
        ]
        if let selectEpisode {
            items.append(UIAction(title: "选集", image: UIImage(systemName: "list.bullet")) { _ in selectEpisode() })
        }
        items.append(UIMenu(
            title: "倍速", image: UIImage(systemName: "gauge.with.dots.needle.67percent"), options: .singleSelection,
            children: speedOptions.map { option in
                UIAction(title: option.speedText, state: option == speed ? .on : .off) { _ in selectSpeed(option) }
            }
        ))
        if VideoEnhancementView.isSupported {
            items.append(UIMenu(
                title: "画质增强", image: UIImage(systemName: "wand.and.stars"), options: .singleSelection,
                children: TvVideoEnhancement.selectable.map { option in
                    UIAction(title: option.title, state: option == videoEnhancement ? .on : .off) { _ in
                        selectVideoEnhancement(option)
                    }
                }
            ))
        }
        items.append(UIAction(title: "一起看", image: UIImage(systemName: "person.2.wave.2")) { _ in showTogether() })
        return items
    }
}

/// 把快进, 快退和拖动进度条的过程写入 App 的日志文件, 用于调查跳转后仍然播放原来内容的问题.
///
/// 每个事件之后的 10 秒内, 每隔 0.5 秒记录一次播放位置.
@MainActor
private final class SeekLogger {
    private let player: AVPlayer
    private let write: (String) -> Void
    private var observation: NSKeyValueObservation?
    private var sampling: Task<Void, Never>?

    init(player: AVPlayer, write: @escaping (String) -> Void) {
        self.player = player
        self.write = write
        observation = player.observe(\.timeControlStatus) { [weak self] _, _ in
            DispatchQueue.main.async { self?.log("status changed") }
        }
    }

    deinit { sampling?.cancel() }

    func log(_ event: String) {
        writeState(event)
        sampling?.cancel()
        sampling = Task { [weak self] in
            for _ in 0..<20 {
                try? await Task.sleep(for: .milliseconds(500))
                guard !Task.isCancelled, let self else { return }
                writeState("sample")
            }
        }
    }

    /// 跳转完成之前, `currentTime` 已经是目标位置, 而 `timebase` 仍然是正在播放的位置
    private func writeState(_ event: String) {
        let item = player.currentItem
        let playing = item?.timebase.map { CMTimebaseGetTime($0).logText } ?? "-"
        let loaded = (item?.loadedTimeRanges ?? []).map(\.timeRangeValue)
            .map { "\($0.start.logText)-\($0.end.logText)" }.joined(separator: ",")
        write(
            "[seek] \(event): time=\(player.currentTime().logText) playing=\(playing) rate=\(player.rate) "
                + "status=\(player.timeControlStatus.rawValue) loaded=[\(loaded)]"
        )
    }
}

private extension CMTime {
    var logText: String { String(format: "%.1f", seconds) }
}

private enum VideoSupport {
    /// 播放器没有找到视频, 例如 TS 分片中的 HEVC
    case missing
    case undecodable
    /// 播放器认为可以解码, 但不一定有画面
    case unknown
}

private extension AVPlayerItem {
    /// 准备好播放后才有结果
    var videoTracks: [AVAssetTrack] { tracks.compactMap(\.assetTrack).filter { $0.mediaType == .video } }

    /// 播放器能否解码视频
    func videoSupport() async -> VideoSupport {
        let videos = videoTracks
        if videos.isEmpty { return .missing }
        for video in videos {
            guard let (isDecodable, formats) = try? await video.load(.isDecodable, .formatDescriptions) else { return .unknown }
            if isDecodable, !formats.contains(where: \.isHighBitDepthH264) { return .unknown }
        }
        return .undecodable
    }
}

private extension CMFormatDescription {
    /// 是否为 10 位以上的 H.264. 系统不能解码, 但 `isDecodable` 仍为 `true`
    var isHighBitDepthH264: Bool {
        guard mediaSubType == .h264,
              let atoms = extensions[.sampleDescriptionExtensionAtoms]?.propertyListRepresentation as? [String: Any],
              let configuration = atoms["avcC"] as? Data, configuration.count > 1
        else { return false }
        // 第二个字节为 profile: High 10, High 4:2:2 和 High 4:4:4 Predictive
        return [110, 122, 244].contains(configuration[configuration.startIndex + 1])
    }
}

/// 进入后台或重新连接播放器时保留当前的画面, 显示到视频重新准备好为止.
///
/// 系统在 App 进入后台后释放视频的画面, 返回后需要重新解码, 期间没有画面. 重新连接播放器时也是如此.
@MainActor
private final class PictureHolder: NSObject {
    private let controller: AVPlayerViewController
    private let onChange: (Bool) -> Void
    /// 位于视频之上, 弹幕和播放控件之下
    private let imageView = UIImageView()
    private var observations: [NSKeyValueObservation] = []
    private var isHeld = false {
        didSet { if isHeld != oldValue { onChange(isHeld) } }
    }

    init(controller: AVPlayerViewController, overlay: UIView, onChange: @escaping (Bool) -> Void) {
        self.controller = controller
        self.onChange = onChange
        super.init()
        imageView.frame = overlay.bounds
        imageView.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        imageView.contentMode = .scaleAspectFit
        imageView.isHidden = true
        overlay.insertSubview(imageView, at: 0)
        let center = NotificationCenter.default
        center.addObserver(
            self, selector: #selector(hold), name: UIApplication.didEnterBackgroundNotification, object: nil
        )
        center.addObserver(
            self, selector: #selector(releaseIfReady), name: UIApplication.didBecomeActiveNotification, object: nil
        )
    }

    @objc
    private func hold() {
        guard !isHeld, controller.isReadyForDisplay, let player = controller.player else { return }
        let image = controller.view.layer.firstPlayerLayer?.displayedImage
        logger.notice("hold picture: \(image != nil), rate \(player.rate)")
        imageView.image = image.map { UIImage(cgImage: $0) }
        imageView.isHidden = false
        isHeld = true
        observations = [
            controller.observe(\.isReadyForDisplay) { [weak self] _, _ in
                DispatchQueue.main.async { self?.releaseIfReady() }
            },
            // 换集或换源后不能显示之前的画面
            player.observe(\.currentItem) { [weak self] _, _ in
                DispatchQueue.main.async { self?.removePicture() }
            },
        ]
    }

    /// 重新创建系统播放界面的进度条, 不影响播放
    func reconnectPlayer() {
        guard !isHeld, let player = controller.player else { return }
        hold()
        guard isHeld else { return }
        logger.notice("reconnect player")
        controller.player = nil
        controller.player = player
    }

    @objc
    private func releaseIfReady() {
        guard controller.isReadyForDisplay, UIApplication.shared.applicationState != .background else { return }
        removePicture()
    }

    func removePicture() {
        guard isHeld else { return }
        logger.notice("release picture")
        observations = []
        imageView.isHidden = true
        imageView.image = nil
        isHeld = false
    }
}

private extension AVPlayerViewController {
    /// 没有显示控制栏, 「简介」面板和浮动按钮时, 焦点所在的视图铺满屏幕
    var isVideoFocused: Bool {
        guard let item = UIFocusSystem.focusSystem(for: view)?.focusedItem as? UIView,
              item.isDescendant(of: view) else { return false }
        return item.convert(item.bounds, to: view).contains(view.bounds)
    }
}

private extension CALayer {
    var firstPlayerLayer: AVPlayerLayer? {
        if let layer = self as? AVPlayerLayer { return layer }
        for layer in sublayers ?? [] {
            if let playerLayer = layer.firstPlayerLayer { return playerLayer }
        }
        return nil
    }
}

private extension AVPlayerLayer {
    /// 正在显示的画面. 在后台不能使用 GPU, 因此由 VideoToolbox 转换
    var displayedImage: CGImage? {
        guard let buffer = displayedPixelBuffer() else { return nil }
        var image: CGImage?
        VTCreateCGImageFromCVPixelBuffer(buffer, options: nil, imageOut: &image)
        return image
    }
}

/// 包含系统播放界面, 并在显示控制栏时提供浮动的跳过按钮.
///
/// 按钮位于控制栏的图标上方. 系统播放界面不会把焦点移到自己的控件之外, 因此从图标向上移动失败时,
/// 由此控制器把焦点移到按钮. 只有包含当前焦点的控制器才能请求移动焦点, 所以需要它作为系统播放界面的上层.
private final class PlayerContainerController: UIViewController {
    let playerController = AVPlayerViewController()
    private let skipButton = UIButton(configuration: .skip)
    /// 从按钮向下回到控制栏
    private let exitGuide = UIFocusGuide()
    private var skipAction: UIAction?
    private var prefersSkipButton = false

    override var preferredFocusEnvironments: [any UIFocusEnvironment] {
        prefersSkipButton ? [skipButton] : [playerController]
    }

    override func viewDidLoad() {
        super.viewDidLoad()
        addChild(playerController)
        let playerView = playerController.view!
        playerView.frame = view.bounds
        playerView.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        view.addSubview(playerView)
        playerController.didMove(toParent: self)

        skipButton.isHidden = true
        skipButton.translatesAutoresizingMaskIntoConstraints = false
        skipButton.addAction(
            UIAction { [weak self] _ in self?.skipAction?.performWithSender(nil, target: nil) },
            for: .primaryActionTriggered
        )
        // 与控制栏的图标相同, 返回键只把焦点移回控制栏而不退出播放
        let backGesture = UITapGestureRecognizer(target: self, action: #selector(leaveSkipButton))
        backGesture.allowedPressTypes = [NSNumber(value: UIPress.PressType.menu.rawValue)]
        skipButton.addGestureRecognizer(backGesture)
        // 位于系统播放界面中, 使它仍然能处理播放键
        playerView.addSubview(skipButton)
        exitGuide.preferredFocusEnvironments = [playerController]
        exitGuide.isEnabled = false
        playerView.addLayoutGuide(exitGuide)
        NSLayoutConstraint.activate([
            // 与控制栏的图标右对齐
            skipButton.trailingAnchor.constraint(equalTo: playerView.trailingAnchor, constant: -80),
            skipButton.bottomAnchor.constraint(equalTo: playerView.bottomAnchor, constant: -320),
            exitGuide.leadingAnchor.constraint(equalTo: playerView.leadingAnchor),
            exitGuide.trailingAnchor.constraint(equalTo: playerView.trailingAnchor),
            exitGuide.topAnchor.constraint(equalTo: skipButton.bottomAnchor),
            exitGuide.bottomAnchor.constraint(equalTo: playerView.bottomAnchor),
        ])
        NotificationCenter.default.addObserver(
            self, selector: #selector(focusMovementDidFail), name: UIFocusSystem.movementDidFailNotification, object: nil
        )
    }

    /// `action` 为 `nil` 时隐藏按钮
    func updateSkipButton(action: UIAction?) {
        skipAction = action
        if let action {
            skipButton.configuration?.title = action.title
            skipButton.configuration?.image = action.image
        }
        skipButton.isHidden = action == nil
    }

    @objc
    private func focusMovementDidFail(_ notification: Notification) {
        guard !skipButton.isHidden,
              let context = notification.userInfo?[UIFocusSystem.focusUpdateContextUserInfoKey] as? UIFocusUpdateContext,
              context.focusHeading.contains(.up),
              let item = context.previouslyFocusedView, item.isDescendant(of: playerController.view) else { return }
        // 焦点在进度条上时, 焦点所在的视图铺满屏幕, 由系统移到图标. 只处理按钮正下方的那一行图标
        let distance = item.convert(item.bounds, to: view).minY - skipButton.convert(skipButton.bounds, to: view).maxY
        guard (0..<100).contains(distance) else { return }
        prefersSkipButton = true
        setNeedsFocusUpdate()
        updateFocusIfNeeded()
        prefersSkipButton = false
    }

    @objc
    private func leaveSkipButton() {
        setNeedsFocusUpdate()
        updateFocusIfNeeded()
    }

    override func didUpdateFocus(in context: UIFocusUpdateContext, with coordinator: UIFocusAnimationCoordinator) {
        super.didUpdateFocus(in: context, with: coordinator)
        exitGuide.isEnabled = context.nextFocusedItem === skipButton
    }
}

private extension UIButton.Configuration {
    static var skip: Self {
        var configuration: Self = if #available(tvOS 26.0, *) { .glass() } else { .gray() }
        configuration.imagePadding = 12
        return configuration
    }
}

private struct SourcePickerView: View {
    let state: TvEpisodePlaybackState?
    let select: (TvMediaOption) -> Void
    let clearManualSource: () -> Void

    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                if let state { automaticRow(state) }
                optionList
            }
            .navigationTitle("数据源")
        }
    }

    /// 正在播放的资源是否由自动选源得到. 手动选择的数据源没有可以播放的资源时, 也会自动使用其他数据源
    private var isAutomatic: Bool {
        guard let state, state.manualSourceName != nil else { return true }
        return state.selectedOption != nil && !state.isManualSourceSelected
    }

    /// 总是在第一行. 选中的是下方的资源时, 表示手动选择
    private func automaticRow(_ state: TvEpisodePlaybackState) -> some View {
        Button {
            if state.manualSourceName != nil { clearManualSource() }
            dismiss()
        } label: {
            HStack {
                VStack(alignment: .leading, spacing: 4) {
                    Text("自动")
                    Text(automaticMessage(state)).font(.caption).foregroundStyle(.secondary)
                }
                Spacer()
                if isAutomatic { Image(systemName: "checkmark") }
            }
        }
    }

    private func automaticMessage(_ state: TvEpisodePlaybackState) -> String {
        guard isAutomatic else { return "恢复自动选源，不影响正在播放的视频" }
        guard let option = state.selectedOption else { return "使用最先可以播放的资源" }
        let current = [option.sourceName, option.alliance, option.resolution]
            .filter { !$0.isEmpty }.joined(separator: " · ")
        if let manualSource = state.manualSourceName {
            return "手动选择的 \(manualSource) 无法使用，正在使用 \(current)"
        }
        return "正在使用 \(current)"
    }

    private var optionList: some View {
        ForEach(state?.options ?? [], id: \.id) { option in
            Button {
                select(option)
                dismiss()
            } label: {
                HStack {
                    VStack(alignment: .leading, spacing: 4) {
                        Text(option.sourceName)
                        Text([option.alliance, option.resolution, option.title]
                            .filter { !$0.isEmpty }.joined(separator: " · "))
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .lineLimit(1)
                    }
                    Spacer()
                    if !isAutomatic, option.id == state?.selectedOptionId { Image(systemName: "checkmark") }
                }
            }
        }
    }
}

private struct EpisodePickerView: View {
    let episodes: [TvEpisode]
    let currentID: Int32?
    let select: (Int32) -> Void

    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List(episodes, id: \.id) { episode in
                Button {
                    if episode.id != currentID { select(episode.id) }
                    dismiss()
                } label: {
                    HStack {
                        Text("第 \(episode.sort) 话  \(episode.name)").lineLimit(1)
                        Spacer()
                        if episode.id == currentID { Image(systemName: "checkmark") }
                    }
                }
            }
            .navigationTitle("选集")
        }
    }
}
