/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

import AnimekoKit
import UIKit

/// 绘制弹幕的图层. 放置规则与上游 Compose 版的 DanmakuHost 相同:
/// 同一轨道内的弹幕不会重叠, 没有空闲轨道时丢弃新弹幕.
///
/// 弹幕位置是 `clock` 的纯函数, `clock` 只在播放时前进, 因此暂停时弹幕静止.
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

    private static let fixedDuration: TimeInterval = 5
    /// 每增长到基准宽度的 2 倍, 速度乘以此倍率
    private static let speedMultiplier: CGFloat = 1.14
    private static let speedFluctuation: CGFloat = 0.0875

    private var config: TvDanmakuConfig?
    private var font = UIFont.systemFont(ofSize: 36, weight: .semibold)
    private var trackHeight: CGFloat = 44
    private var baseTextWidth: CGFloat = 144

    private var floatingTracks: [[Item]] = []
    private var topTracks: [Item?] = []
    private var bottomTracks: [Item?] = []

    /// 在设置和尺寸就绪之前收到的弹幕, 轨道建立后再放置
    private var pending: [(danmaku: TvDanmaku, placeTime: TimeInterval)] = []

    private var trackLayoutSize = CGSize.zero

    private var clock: TimeInterval = 0
    private var displayLink: CADisplayLink?

    var isPlaying = false {
        didSet { displayLink?.isPaused = !isPlaying }
    }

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
        place(danmaku, at: clock)
    }

    /// 清空屏幕, 并把 `list` 放到播放至 `playTimeMillis` 时应处的位置.
    func repopulate(_ list: [TvDanmaku], playTimeMillis: Int64) {
        clear()
        func placeTime(_ danmaku: TvDanmaku) -> TimeInterval {
            clock - TimeInterval(playTimeMillis - danmaku.playTimeMillis) / 1000
        }
        let sorted = list.sorted { $0.playTimeMillis < $1.playTimeMillis }
        for danmaku in sorted where danmaku.location == .floating {
            place(danmaku, at: placeTime(danmaku))
        }
        // 固定弹幕优先保留最新的
        for danmaku in sorted.reversed() where danmaku.location != .floating {
            place(danmaku, at: placeTime(danmaku))
        }
        updatePositions()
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
        for item in fixed { place(item.danmaku, at: item.placeTime) }
        for (danmaku, placeTime) in pending { place(danmaku, at: placeTime) }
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

    private func place(_ danmaku: TvDanmaku, at placeTime: TimeInterval) {
        guard let config, bounds.width > 0 else {
            pending.append((danmaku, placeTime))
            return
        }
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
        NSAttributedString(string: danmaku.text, attributes: [.font: font]).size().width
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

    private func render(_ danmaku: TvDanmaku, config: TvDanmakuConfig, into target: CALayer, y: CGFloat) {
        let rgb = config.enableColor ? danmaku.color : 0xFFFFFF
        let color = UIColor(
            red: CGFloat((rgb >> 16) & 0xFF) / 255,
            green: CGFloat((rgb >> 8) & 0xFF) / 255,
            blue: CGFloat(rgb & 0xFF) / 255,
            alpha: 1
        )
        // 描边宽度以 1920pt 宽的屏幕为基准
        let strokeWidth = CGFloat(config.strokeWidth) * unit / 2
        // strokeWidth 属性是字号的百分比, 正数表示只描边
        let border = NSAttributedString(string: danmaku.text, attributes: [
            .font: font,
            .strokeColor: UIColor.black,
            .strokeWidth: strokeWidth / font.pointSize * 100,
        ])
        let text = NSAttributedString(string: danmaku.text, attributes: [.font: font, .foregroundColor: color])

        let inset = strokeWidth / 2
        let textSize = text.size()
        let size = CGSize(width: ceil(textSize.width) + inset * 2, height: ceil(textSize.height) + inset * 2)
        let format = UIGraphicsImageRendererFormat(for: traitCollection)
        format.opaque = false
        let image = UIGraphicsImageRenderer(size: size, format: format).image { context in
            context.cgContext.setLineJoin(.round)
            let origin = CGPoint(x: inset, y: inset)
            border.draw(at: origin)
            text.draw(at: origin)
        }

        target.anchorPoint = .zero
        target.bounds = CGRect(origin: .zero, size: size)
        target.contents = image.cgImage
        target.contentsScale = image.scale
        // 位置每帧更新, 不需要隐式动画
        target.actions = ["position": NSNull(), "contents": NSNull(), "bounds": NSNull(), "onOrderIn": NSNull()]
        target.position.y = y
        layer.addSublayer(target)
    }

    @objc private func tick(_ link: CADisplayLink) {
        // 限制单帧步长, 避免卡顿后弹幕瞬移
        clock += min(link.targetTimestamp - link.timestamp, 0.1)
        updatePositions()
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
