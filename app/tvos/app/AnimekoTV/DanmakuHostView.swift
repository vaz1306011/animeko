/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

import AnimekoKit
import AVFoundation
import UIKit

/// 绘制弹幕的图层. 放置规则与上游 Compose 版的 DanmakuHost 相同:
/// 同一轨道内的弹幕不会重叠, 没有空闲轨道时丢弃新弹幕.
///
/// 弹幕位置是 `clock` 的纯函数, `clock` 只在播放时前进, 因此暂停和缓冲时弹幕静止.
final class DanmakuHostView: UIView {
    private struct Item {
        let danmaku: TvDanmaku
        let layer: CALayer
        let width: CGFloat
        /// 弹幕出现在屏幕右侧 (滚动弹幕) 或开始显示 (固定弹幕) 的时刻
        let placeTime: TimeInterval
        /// 随机的速度倍率, 固定弹幕为 0
        let multiplier: CGFloat
        /// 单位 pt/s, 固定弹幕为 0
        let speed: CGFloat
    }

    /// 决定弹幕图片内容的所有参数
    private struct ImageKey: Hashable {
        let text: String
        let rgb: Int32
        let font: UIFont
        let strokeWidth: CGFloat
        let scale: CGFloat
    }

    private static let fixedDuration: TimeInterval = 5
    /// 每增长到基准宽度的 2 倍, 速度乘以此倍率
    private static let speedMultiplier: CGFloat = 1.14
    private static let speedFluctuation: CGFloat = 0.0875

    private var config: TvDanmakuConfig?
    private var font = UIFont.systemFont(ofSize: 36, weight: .semibold)
    private var trackHeight: CGFloat = 44
    private var baseTextWidth: CGFloat = 144

    /// 跳转前后的屏幕上有许多相同的弹幕, 缓存宽度和图片以避免重复计算
    private var textSizes: [String: CGSize] = [:]
    private let images = ImageCache()

    private var floatingTracks: [[Item]] = []
    private var topTracks: [Item?] = []
    private var bottomTracks: [Item?] = []

    /// 等待放置的弹幕: 设置和尺寸还没有就绪, 或者正在测量文字
    private var pending: [(danmaku: TvDanmaku, placeTime: TimeInterval)] = []
    private var isMeasuring = false
    private let measureQueue = DispatchQueue(label: "org.openani.animeko.tvos.danmaku.measure", qos: .userInitiated)

    private var trackLayoutSize = CGSize.zero

    private var clock: TimeInterval = 0
    private var displayLink: CADisplayLink?
    /// 上一次刷新的 `targetTimestamp`
    private var lastTargetTimestamp: TimeInterval?

    /// 弹幕所在的视频. 没有视频时, 弹幕只由 `isPlaying` 控制
    weak var player: AVPlayer?

    /// 播放器在缓冲时也可能是播放状态, 因此还需要检查 `isVideoMoving`
    var isPlaying = false {
        didSet {
            displayLink?.isPaused = !isPlaying
            // 暂停的时间不计入弹幕的时间
            if !isPlaying { lastTargetTimestamp = nil }
        }
    }

    /// 视频的画面是否已经显示, 包括暂时保留的画面. 声音可能先于画面开始播放, 此时视频的时间也在前进
    var isPictureVisible = false

    /// 设置以 960dp 宽的屏幕为基准, tvOS 的画布宽 1920pt.
    private var unit: CGFloat { bounds.width / 960 }

    override init(frame: CGRect) {
        super.init(frame: frame)
        isUserInteractionEnabled = false
        clipsToBounds = true
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func didMoveToWindow() {
        super.didMoveToWindow()
        displayLink?.invalidate()
        displayLink = nil
        guard window != nil else { return }
        let link = CADisplayLink(target: self, selector: #selector(tick))
        link.isPaused = !isPlaying
        link.add(to: .main, forMode: .common)
        displayLink = link
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        // 添加弹幕图层也会触发布局, 只有尺寸变化才需要重建轨道
        guard bounds.size != trackLayoutSize else { return }
        trackLayoutSize = bounds.size
        updateTracks()
    }

    func apply(_ config: TvDanmakuConfig) {
        let needsLayout = self.config.map { !$0.hasSameLayout(other: config) } ?? true
        self.config = config
        layer.opacity = config.alpha
        if needsLayout { updateTracks() }
    }

    func add(_ danmaku: TvDanmaku) {
        pending.append((danmaku, clock))
        placePending()
    }

    /// 清空屏幕, 并把 `list` 放到播放至 `playTimeMillis` 时应处的位置.
    func repopulate(_ list: [TvDanmaku], playTimeMillis: Int64) {
        clear()
        func placeTime(_ danmaku: TvDanmaku) -> TimeInterval {
            clock - TimeInterval(playTimeMillis - danmaku.playTimeMillis) / 1000
        }
        let sorted = list.sorted { $0.playTimeMillis < $1.playTimeMillis }
        // 固定弹幕优先保留最新的
        let ordered = sorted.filter { $0.location == .floating } + sorted.reversed().filter { $0.location != .floating }
        pending = ordered.map { ($0, placeTime($0)) }
        placePending()
    }

    // MARK: - 轨道

    /// 按当前设置重建轨道. 屏幕上的弹幕保持在原来的位置, 只移除放不下的.
    private func updateTracks() {
        guard let config, bounds.width > 0 else { return }
        let pending = pending
        let floating = floatingTracks.enumerated().flatMap { index, track in
            track.map { (index: index, item: $0, left: left($0)) }
        }
        let fixed = (topTracks + bottomTracks).compactMap { $0 }
        clear()
        textSizes = [:]
        font = .systemFont(ofSize: CGFloat(config.fontSize) * unit, weight: UIFont.Weight(cssWeight: config.fontWeight))
        let baseSize = NSAttributedString(string: "哈哈哈哈", attributes: [.font: font]).size()
        baseTextWidth = baseSize.width
        trackHeight = ceil(baseSize.height + 2 * unit)
        let count = max(1, Int(bounds.height / trackHeight * CGFloat(config.displayArea)))
        floatingTracks = Array(repeating: [], count: config.enableFloating ? count : 0)
        topTracks = Array(repeating: nil, count: config.enableTop ? count : 0)
        bottomTracks = Array(repeating: nil, count: config.enableBottom ? count : 0)
        for (index, item, left) in floating {
            let speed = self.speed(config, multiplier: item.multiplier)
            placeFloating(
                item.danmaku, config: config, at: clock - TimeInterval((bounds.width - left) / speed),
                multiplier: item.multiplier, preferredTrack: index
            )
        }
        for item in fixed { place(item.danmaku, config: config, at: item.placeTime) }
        self.pending = pending
        placePending()
    }

    /// 放置 `pending` 中的弹幕. 遇到没有用过的文字时, 系统可能需要载入字体, 会阻塞约 0.1 秒,
    /// 因此先在后台测量, 完成后再放置.
    private func placePending() {
        guard let config, bounds.width > 0, !isMeasuring else { return }
        let texts = Set(pending.lazy.map(\.danmaku.text).filter { [textSizes] in textSizes[$0] == nil })
        guard texts.isEmpty else {
            isMeasuring = true
            measureQueue.async { [font, weak self] in
                let sizes = texts.map { ($0, Self.measure($0, font: font)) }
                DispatchQueue.main.async { self?.finishMeasuring(sizes, font: font) }
            }
            return
        }
        let items = pending
        pending = []
        for (danmaku, placeTime) in items { place(danmaku, config: config, at: placeTime) }
    }

    private func finishMeasuring(_ sizes: [(String, CGSize)], font: UIFont) {
        isMeasuring = false
        // 测量期间可能修改了字号
        if self.font == font {
            if textSizes.count >= 1000 { textSizes = [:] }
            textSizes.merge(sizes) { $1 }
        }
        placePending()
    }

    private func speed(_ config: TvDanmakuConfig, multiplier: CGFloat) -> CGFloat {
        CGFloat(config.speed) * unit * multiplier
    }

    private func clear() {
        pending = []
        layer.sublayers?.forEach { $0.removeFromSuperlayer() }
        for index in floatingTracks.indices { floatingTracks[index] = [] }
        for index in topTracks.indices { topTracks[index] = nil }
        for index in bottomTracks.indices { bottomTracks[index] = nil }
    }

    private func place(_ danmaku: TvDanmaku, config: TvDanmakuConfig, at placeTime: TimeInterval) {
        switch danmaku.location {
        case .top: placeFixed(danmaku, config: config, at: placeTime, tracks: &topTracks, fromBottom: false)
        case .bottom: placeFixed(danmaku, config: config, at: placeTime, tracks: &bottomTracks, fromBottom: true)
        default:
            let width = textWidth(danmaku)
            guard width > 0 else { return }
            let multiplier = max(1, pow(Self.speedMultiplier, log2(width / baseTextWidth)))
                + .random(in: -Self.speedFluctuation...Self.speedFluctuation)
            placeFloating(danmaku, config: config, at: placeTime, multiplier: multiplier)
        }
    }

    private func textWidth(_ danmaku: TvDanmaku) -> CGFloat {
        textSize(danmaku.text).width
    }

    private func textSize(_ text: String) -> CGSize {
        if let size = textSizes[text] { return size }
        let size = Self.measure(text, font: font)
        textSizes[text] = size
        return size
    }

    private static func measure(_ text: String, font: UIFont) -> CGSize {
        NSAttributedString(string: text, attributes: [.font: font]).size()
    }

    private func placeFloating(
        _ danmaku: TvDanmaku, config: TvDanmakuConfig, at placeTime: TimeInterval,
        multiplier: CGFloat, preferredTrack: Int? = nil
    ) {
        let item = Item(
            danmaku: danmaku, layer: CALayer(), width: textWidth(danmaku), placeTime: placeTime,
            multiplier: multiplier, speed: speed(config, multiplier: multiplier)
        )
        guard right(item) > 0 else { return }
        let preferred = preferredTrack.flatMap { floatingTracks.indices.contains($0) ? $0 : nil }
        for index in [preferred].compactMap({ $0 }) + floatingTracks.indices {
            guard let position = insertionIndex(of: item, in: floatingTracks[index]) else { continue }
            floatingTracks[index].insert(item, at: position)
            render(danmaku, config: config, into: item.layer, y: CGFloat(index) * trackHeight)
            item.layer.position.x = left(item)
            return
        }
    }

    private func placeFixed(
        _ danmaku: TvDanmaku, config: TvDanmakuConfig, at placeTime: TimeInterval,
        tracks: inout [Item?], fromBottom: Bool
    ) {
        guard clock - placeTime < Self.fixedDuration,
              let index = tracks.firstIndex(where: { $0 == nil }) else { return }
        let layer = CALayer()
        let y = fromBottom ? bounds.height - CGFloat(index + 1) * trackHeight : CGFloat(index) * trackHeight
        render(danmaku, config: config, into: layer, y: y)
        layer.position.x = (bounds.width - layer.bounds.width) / 2
        tracks[index] = Item(
            danmaku: danmaku, layer: layer, width: layer.bounds.width, placeTime: placeTime, multiplier: 0, speed: 0
        )
    }

    private func left(_ item: Item) -> CGFloat {
        bounds.width - CGFloat(clock - item.placeTime) * item.speed
    }

    /// 包含弹幕之间的最小间隔
    private func right(_ item: Item) -> CGFloat {
        left(item) + item.width + CGFloat(config?.safeSeparation ?? 0) * unit
    }

    /// 返回 `item` 在轨道中按从左到右排列的插入位置. 现在或滚动途中会重叠时返回 nil.
    private func insertionIndex(of item: Item, in track: [Item]) -> Int? {
        let index = track.firstIndex { left($0) > left(item) } ?? track.count
        if index > 0, !isSeparated(track[index - 1], item) { return nil }
        if index < track.count, !isSeparated(item, track[index]) { return nil }
        return index
    }

    /// `next` 到达屏幕左侧之前, 是否始终不会追上 `previous`.
    private func isSeparated(_ previous: Item, _ next: Item) -> Bool {
        right(previous) <= left(next)
            && right(previous) / previous.speed <= left(next) / next.speed
    }

    // MARK: - 绘制

    /// 设置图层的尺寸和位置. 图片在后台绘制, 完成后才显示, 因此跳转时填充整个屏幕也不会阻塞主线程.
    private func render(_ danmaku: TvDanmaku, config: TvDanmakuConfig, into target: CALayer, y: CGFloat) {
        // 描边宽度以 1920pt 宽的屏幕为基准
        let strokeWidth = CGFloat(config.strokeWidth) * unit / 2
        let textSize = textSize(danmaku.text)
        let size = CGSize(width: ceil(textSize.width) + strokeWidth, height: ceil(textSize.height) + strokeWidth)
        let key = ImageKey(
            text: danmaku.text, rgb: config.enableColor ? danmaku.color : 0xFFFFFF, font: font,
            strokeWidth: strokeWidth, scale: max(traitCollection.displayScale, 1)
        )

        target.anchorPoint = .zero
        target.bounds = CGRect(origin: .zero, size: size)
        target.contentsScale = key.scale
        // 位置每帧更新, 不需要隐式动画
        target.actions = ["position": NSNull(), "contents": NSNull(), "bounds": NSNull(), "onOrderIn": NSNull()]
        target.position.y = y
        layer.addSublayer(target)
        images.load(key, size: size, into: target)
    }

    /// 在后台绘制弹幕图片, 并缓存最近使用的图片. 只能在主线程使用.
    private final class ImageCache {
        private final class Key: NSObject {
            let value: ImageKey
            init(_ value: ImageKey) { self.value = value }
            override var hash: Int { value.hashValue }
            override func isEqual(_ object: Any?) -> Bool { (object as? Key)?.value == value }
        }

        private let cache = NSCache<Key, CGImage>()
        private let queue = DispatchQueue(label: "org.openani.animeko.tvos.danmaku", qos: .userInitiated)

        init() { cache.totalCostLimit = 32 * 1024 * 1024 }

        func load(_ value: ImageKey, size: CGSize, into target: CALayer) {
            let key = Key(value)
            if let image = cache.object(forKey: key) {
                target.contents = image
                return
            }
            queue.async { [cache, weak target] in
                // 连续跳转时, 已经移除的弹幕不需要绘制
                guard target?.superlayer != nil else { return }
                let image: CGImage
                if let cached = cache.object(forKey: key) {
                    image = cached
                } else {
                    guard let drawn = Self.draw(value, size: size) else { return }
                    cache.setObject(drawn, forKey: key, cost: drawn.bytesPerRow * drawn.height)
                    image = drawn
                }
                DispatchQueue.main.async { target?.contents = image }
            }
        }

        private static func draw(_ key: ImageKey, size: CGSize) -> CGImage? {
            let color = UIColor(
                red: CGFloat((key.rgb >> 16) & 0xFF) / 255,
                green: CGFloat((key.rgb >> 8) & 0xFF) / 255,
                blue: CGFloat(key.rgb & 0xFF) / 255,
                alpha: 1
            )
            // strokeWidth 属性是字号的百分比, 正数表示只描边
            let border = NSAttributedString(string: key.text, attributes: [
                .font: key.font,
                .strokeColor: UIColor.black,
                .strokeWidth: key.strokeWidth / key.font.pointSize * 100,
            ])
            let text = NSAttributedString(string: key.text, attributes: [.font: key.font, .foregroundColor: color])
            let format = UIGraphicsImageRendererFormat()
            format.scale = key.scale
            format.opaque = false
            return UIGraphicsImageRenderer(size: size, format: format).image { context in
                context.cgContext.setLineJoin(.round)
                let origin = CGPoint(x: key.strokeWidth / 2, y: key.strokeWidth / 2)
                border.draw(at: origin)
                text.draw(at: origin)
            }.cgImage
        }
    }

    @objc private func tick(_ link: CADisplayLink) {
        // 掉帧时两次刷新的间隔大于一帧, 按实际的间隔前进才能与视频同步
        let elapsed = link.targetTimestamp - (lastTargetTimestamp ?? link.timestamp)
        lastTargetTimestamp = link.targetTimestamp
        guard isVideoMoving else { return }
        isHidden = false
        // 限制单次步长, 避免长时间卡顿后弹幕瞬移
        clock += min(elapsed, 0.1)
        updatePositions()
    }

    /// 画面已经显示, 并且视频的时间正在前进
    private var isVideoMoving: Bool {
        guard let player else { return true }
        guard isPictureVisible, let timebase = player.currentItem?.timebase else { return false }
        return CMTimebaseGetRate(timebase) > 0
    }

    private func updatePositions() {
        for index in floatingTracks.indices {
            floatingTracks[index].removeAll { item in
                guard right(item) <= 0 else { return false }
                item.layer.removeFromSuperlayer()
                return true
            }
            for item in floatingTracks[index] { item.layer.position.x = left(item) }
        }
        removeExpired(&topTracks)
        removeExpired(&bottomTracks)
    }

    private func removeExpired(_ tracks: inout [Item?]) {
        for index in tracks.indices {
            guard let item = tracks[index], clock - item.placeTime >= Self.fixedDuration else { continue }
            item.layer.removeFromSuperlayer()
            tracks[index] = nil
        }
    }
}

private extension UIFont.Weight {
    /// `cssWeight` 为 100 到 900 的字重
    init(cssWeight: Int32) {
        switch cssWeight {
        case ..<200: self = .ultraLight
        case ..<300: self = .thin
        case ..<400: self = .light
        case ..<500: self = .regular
        case ..<600: self = .medium
        case ..<700: self = .semibold
        case ..<800: self = .bold
        case ..<900: self = .heavy
        default: self = .black
        }
    }
}
