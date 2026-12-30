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
import MetalKit
import os

private let logger = Logger(subsystem: "org.openani.animeko.tvos", category: "enhancement")

/// 位于系统播放界面的视频之上, 弹幕之下, 显示由 iOS 版的 `RawMetalRenderer` 增强后的画面.
///
/// 系统播放界面仍然正常播放. 以下情况不增强, 直接显示它的画面: HDR 视频, 因为渲染器只输出 SDR;
/// 选择了内嵌字幕, 因为字幕由系统绘制在视频上, 会被遮住; 以及渲染失败.
final class VideoEnhancementView: UIView, MTKViewDelegate {
    /// 渲染器使用的 `dispatchThreads` 从 A11 开始支持, 因此不包括 Apple TV HD 和第一代 Apple TV 4K
    static let isSupported: Bool = {
        #if targetEnvironment(simulator)
        // 使用 Mac 的 GPU, 但报告的级别较低
        true
        #else
        MTLCreateSystemDefaultDevice()?.supportsFamily(.apple4) == true
        #endif
    }()

    var mode = TvVideoEnhancement.off {
        didSet { if mode != oldValue { updateRenderer() } }
    }

    private var player: AVPlayer?
    private var itemObservation: NSKeyValueObservation?
    private var statusObservation: NSKeyValueObservation?
    private var renderers: [TvVideoEnhancement: RawMetalRenderer] = [:]
    private var renderer: RawMetalRenderer?
    private var metalView: MTKView?
    private var prepareTask: Task<Void, Never>?
    private var attachTask: Task<Void, Never>?
    /// 当前视频的内嵌字幕
    private var subtitles: (item: AVPlayerItem, group: AVMediaSelectionGroup)?
    /// 已经提交给 GPU 的帧数, 与 `RawMetalRenderer.completedPresentations` 对应
    private var submittedCount = 0
    private var lastSubmitTime: CFTimeInterval = 0
    private var attached: (item: AVPlayerItem, output: AVPlayerItemVideoOutput)?

    override init(frame: CGRect) {
        super.init(frame: frame)
        isUserInteractionEnabled = false
        let center = NotificationCenter.default
        center.addObserver(
            self, selector: #selector(mediaSelectionDidChange),
            name: AVPlayerItem.mediaSelectionDidChangeNotification, object: nil
        )
        // 在后台不能使用 GPU
        center.addObserver(
            self, selector: #selector(pause), name: UIApplication.didEnterBackgroundNotification, object: nil
        )
        center.addObserver(
            self, selector: #selector(resume), name: UIApplication.didBecomeActiveNotification, object: nil
        )
    }

    @available(*, unavailable)
    required init?(coder: NSCoder) { fatalError("init(coder:) is not supported") }

    /// 使用 `player` 的画面, 为 `nil` 时停止. 必须在移除界面时停止.
    func setPlayer(_ player: AVPlayer?) {
        guard self.player !== player else { return }
        self.player = player
        itemObservation = player?.observe(\.currentItem) { [weak self] _, _ in
            DispatchQueue.main.async { self?.attach() }
        }
        attach()
    }

    private func updateRenderer() {
        prepareTask?.cancel()
        prepareTask = nil
        renderer = nil
        attach()
        guard mode != .off else { return }
        let mode = mode
        let isQuality = mode == .quality
        if let prepared = renderers[mode] { return use(prepared) }
        prepareTask = Task { [weak self] in
            do {
                // 编译着色器需要一些时间
                let prepared = try await Task.detached(priority: .userInitiated) {
                    guard let device = MTLCreateSystemDefaultDevice() else { throw CocoaError(.featureUnsupported) }
                    let renderer = try RawMetalRenderer(device: device, quality: isQuality)
                    renderer.performanceEnabled = true
                    renderer.qualityEnabled = isQuality
                    return UncheckedSendable(renderer)
                }.value.value
                guard !Task.isCancelled, let self else { return }
                renderers[mode] = prepared
                use(prepared)
            } catch {
                logger.error("cannot prepare: \(error, privacy: .public)")
            }
        }
    }

    private func use(_ renderer: RawMetalRenderer) {
        renderer.onFailure = { [weak self, weak renderer] message in
            DispatchQueue.main.async {
                guard let self, let renderer, self.renderer === renderer else { return }
                logger.error("failed: \(message, privacy: .public)")
                self.detach()
            }
        }
        self.renderer = renderer
        attach()
    }

    /// 开始显示当前视频增强后的画面
    private func attach() {
        detach()
        guard let renderer, let item = player?.currentItem else { return }
        guard item.status == .readyToPlay else {
            // 就绪后才有视频轨道
            statusObservation = item.observe(\.status) { [weak self] _, _ in
                DispatchQueue.main.async { self?.attach() }
            }
            return
        }
        attachTask = Task { [weak self] in
            let track = item.tracks.compactMap(\.assetTrack).first { $0.mediaType == .video }
            let properties = try? await track?.load(.preferredTransform, .formatDescriptions)
            let subtitles = try? await item.asset.loadMediaSelectionGroup(for: .legible)
            guard !Task.isCancelled, let self, self.renderer === renderer, player?.currentItem === item else { return }
            if properties?.1.contains(where: \.isHDR) == true { return logger.notice("skipped: HDR") }
            self.subtitles = subtitles.map { (item, $0) }
            if isSubtitleSelected { return logger.notice("skipped: subtitles") }
            renderer.presentationTransform = properties?.0 ?? .identity
            show(renderer, item: item)
        }
    }

    private func show(_ renderer: RawMetalRenderer, item: AVPlayerItem) {
        let output = AVPlayerItemVideoOutput(pixelBufferAttributes: [
            kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_32BGRA,
            kCVPixelBufferMetalCompatibilityKey as String: true,
        ])
        // 不增强时, 以及进入后台时保留的画面需要系统播放界面的画面
        output.suppressesPlayerRendering = false
        item.add(output)
        attached = (item, output)
        renderer.failure = nil
        renderer.output = output
        renderer.onEnhancedFrame = { [weak renderer] _ in
            logger.notice("first enhanced frame")
            renderer?.onEnhancedFrame = nil
        }
        let view = MTKView(frame: bounds, device: MTLCreateSystemDefaultDevice())
        view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        // 第一帧完成前, 以及画面四周的黑边, 显示下方的系统播放界面
        view.isOpaque = false
        view.backgroundColor = .clear
        view.clearColor = MTLClearColorMake(0, 0, 0, 0)
        view.preferredFramesPerSecond = 60
        view.delegate = self
        view.isPaused = UIApplication.shared.applicationState == .background
        addSubview(view)
        metalView = view
    }

    private func detach() {
        statusObservation = nil
        attachTask?.cancel()
        attachTask = nil
        metalView?.isPaused = true
        metalView?.delegate = nil
        metalView?.removeFromSuperview()
        metalView = nil
        submittedCount = 0
        guard let attached else { return }
        attached.item.remove(attached.output)
        self.attached = nil
        for renderer in renderers.values {
            renderer.output = nil
            renderer.clearFrame()
        }
    }

    func mtkView(_ view: MTKView, drawableSizeWillChange size: CGSize) {
        renderer?.mtkView(view, drawableSizeWillChange: size)
    }

    /// 最多同时处理两帧. `MTKView` 共有三个 drawable, 用完后主线程会停下来等待 GPU, 弹幕和播放控件也会卡住,
    /// 因此 GPU 跟不上时跳过一些帧.
    func draw(in view: MTKView) {
        guard let renderer else { return }
        let completedCount = renderer.completedPresentations.value
        let now = CACurrentMediaTime()
        // 渲染器可能取出了一帧但没有提交, 或者重新提交了同一帧, 因此需要校正
        if submittedCount < completedCount || now - lastSubmitTime > 0.5 { submittedCount = completedCount }
        guard submittedCount - completedCount < 2 else { return }
        let lastFrameTime = renderer.lastFrameTime
        renderer.draw(in: view)
        guard renderer.lastFrameTime != lastFrameTime else { return }
        submittedCount += 1
        lastSubmitTime = now
    }

    @objc
    private func mediaSelectionDidChange(_ notification: Notification) {
        DispatchQueue.main.async { [weak self] in
            guard let self, let subtitles, notification.object as? AVPlayerItem === subtitles.item,
                  subtitles.item === player?.currentItem else { return }
            // 添加和移除 output 时也会发送这个通知, 所以只在需要改变时处理
            if isSubtitleSelected == (attached != nil) { attach() }
        }
    }

    private var isSubtitleSelected: Bool {
        guard let subtitles else { return false }
        return subtitles.item.currentMediaSelection.selectedMediaOption(in: subtitles.group) != nil
    }

    @objc
    private func pause() { metalView?.isPaused = true }

    @objc
    private func resume() { metalView?.isPaused = false }
}

/// 在后台创建后只由主线程使用
private struct UncheckedSendable<Value>: @unchecked Sendable {
    let value: Value

    init(_ value: Value) { self.value = value }
}

private extension CMFormatDescription {
    var isHDR: Bool {
        guard let transfer = extensions[.transferFunction]?.propertyListRepresentation as? String else { return false }
        return [kCMFormatDescriptionTransferFunction_SMPTE_ST_2084_PQ, kCMFormatDescriptionTransferFunction_ITU_R_2100_HLG]
            .contains(transfer as CFString)
    }
}
