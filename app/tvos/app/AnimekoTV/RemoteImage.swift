/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

import SwiftUI
import os

private let logger = Logger(subsystem: "org.openani.animeko.tvos", category: "image")

/// 加载网络图片, 加载前和失败时显示占位背景, 失败后在显示期间自动重试. 最近显示过的图片会立即显示.
struct RemoteImage: View {
    let url: String
    var isBlurred = false
    /// 图片较长的一边的最大像素数, 默认足够显示列表中的封面
    var maxPixelLength = RemoteImageKey.defaultMaxPixelLength

    @State private var loaded: (key: RemoteImageKey, image: UIImage)?

    var body: some View {
        let key = RemoteImageKey(url: url, maxPixelLength: maxPixelLength)
        // task 在首次显示之后才执行, 因此在这里读取内存缓存, 避免闪现占位背景
        // 需要更清晰的图片时, 例如打开条目详情, 加载完成前显示缓存中较小的图片或之前的图片
        let image = loaded?.key == key ? loaded?.image : RemoteImageLoader.shared.cachedImage(url) ?? loaded?.image
        ZStack {
            if let image {
                Image(uiImage: image).resizable().scaledToFill().blur(radius: isBlurred ? 40 : 0, opaque: true)
            } else {
                Rectangle().fill(.quaternary)
            }
        }
        .task(id: key) {
            guard loaded?.key != key, let image = await RemoteImageLoader.shared.image(key),
                  !Task.isCancelled else { return }
            loaded = (key, image)
        }
    }
}

struct RemoteImageKey: Hashable {
    static let defaultMaxPixelLength: CGFloat = 800

    let url: String
    var maxPixelLength = defaultMaxPixelLength
}

/// 下载图片, 并缓存解码后的图片和下载的文件.
@MainActor
final class RemoteImageLoader {
    static let shared = RemoteImageLoader()

    /// 每个地址缩小后的图片, 足够保留很长的列表中的所有封面. 滚动回来时先显示它, 再从磁盘缓存读取清晰的图片
    private let previews: NSCache<NSString, UIImage> = {
        let cache = NSCache<NSString, UIImage>()
        cache.totalCostLimit = 100 << 20
        return cache
    }()

    /// 每个地址解码后的图片, 约 160 张列表中的封面. 系统内存不足时会自动清除
    private let images: NSCache<NSString, CachedImage> = {
        let cache = NSCache<NSString, CachedImage>()
        cache.totalCostLimit = 300 << 20
        return cache
    }()

    private static let previewPixelLength: CGFloat = 240

    private var loadingTasks: [RemoteImageKey: Task<UIImage?, Error>] = [:]
    /// 服务器上没有的图片, 不需要预先加载
    private var missingURLs: Set<String> = []

    /// 按地址缓存, 不检查是否过期. 超过容量时 `URLCache` 可能清除所有图片, 因此容量必须足够保存所有收藏的封面.
    /// 系统空间不足时会自动清除
    private let session: URLSession = {
        let configuration = URLSessionConfiguration.default
        configuration.urlCache = URLCache(
            memoryCapacity: 0,
            diskCapacity: 1 << 30,
            directory: URL.cachesDirectory.appending(path: "images")
        )
        configuration.requestCachePolicy = .returnCacheDataElseLoad
        // 连接停滞时尽快重试
        configuration.timeoutIntervalForRequest = 15
        return URLSession(configuration: configuration)
    }()

    private init() {}

    /// 释放清晰的图片, 为播放视频留出内存. 正在显示的图片不受影响.
    /// 其他图片再次显示时, 先显示缩小后的图片, 再从磁盘缓存读取
    func releaseImages() { images.removeAllObjects() }

    /// 可能比需要的小
    func cachedImage(_ url: String) -> UIImage? {
        images.object(forKey: url as NSString)?.image ?? previews.object(forKey: url as NSString)
    }

    /// 网络或服务器出错时一直重试, 直到加载成功或当前任务取消.
    ///
    /// - Returns: 取消, 图片不存在或无法解码时为 `nil`
    func image(_ key: RemoteImageKey) async -> UIImage? {
        var retryDelay = 1
        while !Task.isCancelled {
            if let cached = images.object(forKey: key.url as NSString), cached.maxPixelLength >= key.maxPixelLength {
                return cached.image
            }
            do {
                return try await loadingTask(key).value
            } catch {
                logger.error("failed to load \(key.url, privacy: .public): \(error, privacy: .public)")
                if let error = error as? RemoteImageHTTPError, !error.isTemporary { return nil }
            }
            try? await Task.sleep(for: .seconds(retryDelay))
            retryDelay = min(retryDelay * 2, 30)
        }
        return nil
    }

    /// 预先加载即将显示的图片. 失败时不重试, 显示时会再次加载.
    func prefetch(_ urls: some Sequence<String>) {
        for url in urls where images.object(forKey: url as NSString) == nil && !missingURLs.contains(url) {
            _ = loadingTask(RemoteImageKey(url: url))
        }
    }

    /// 加载一次图片, 同时显示的相同图片只加载一次. 图片离开屏幕后仍会完成并写入缓存, 滚动回来时不需要重新加载.
    private func loadingTask(_ key: RemoteImageKey) -> Task<UIImage?, Error> {
        if let task = loadingTasks[key] { return task }
        let task = Task {
            defer { loadingTasks[key] = nil }
            do {
                return try await load(key)
            } catch let error as RemoteImageHTTPError where !error.isTemporary {
                missingURLs.insert(key.url)
                throw error
            }
        }
        loadingTasks[key] = task
        return task
    }

    private func load(_ key: RemoteImageKey) async throws -> UIImage? {
        guard let url = URL(string: key.url) else { return nil }
        let data = try await data(from: url)
        guard let original = UIImage(data: data),
              let image = await original.byPreparingThumbnail(ofSize: original.size.fitting(key.maxPixelLength))
        else {
            logger.error("cannot decode \(key.url, privacy: .public)")
            return nil
        }
        let cached = CachedImage(image: image, maxPixelLength: key.maxPixelLength)
        images.setObject(cached, forKey: key.url as NSString, cost: image.decodedSize)
        if previews.object(forKey: key.url as NSString) == nil,
           let preview = await image.byPreparingThumbnail(ofSize: image.size.fitting(Self.previewPixelLength)) {
            previews.setObject(preview, forKey: key.url as NSString, cost: preview.decodedSize)
        }
        return image
    }

    /// 下载图片文件, 优先使用磁盘缓存.
    func data(from url: URL) async throws -> Data {
        let (data, response) = try await session.data(from: url)
        if let response = response as? HTTPURLResponse, response.statusCode != 200 {
            throw RemoteImageHTTPError(statusCode: response.statusCode)
        }
        return data
    }
}

private struct RemoteImageHTTPError: Error {
    let statusCode: Int

    /// 稍后重试可能成功. 例如 404 表示没有图片, 不需要重试
    var isTemporary: Bool { statusCode >= 500 || statusCode == 408 || statusCode == 429 }
}

private final class CachedImage {
    let image: UIImage
    let maxPixelLength: CGFloat

    init(image: UIImage, maxPixelLength: CGFloat) {
        self.image = image
        self.maxPixelLength = maxPixelLength
    }
}

private extension UIImage {
    /// 解码后占用的字节数
    var decodedSize: Int { cgImage.map { $0.bytesPerRow * $0.height } ?? 0 }
}

extension CGSize {
    /// 按比例缩小到较长的一边不超过 `length`, 不放大.
    func fitting(_ length: CGFloat) -> CGSize {
        let scale = min(1, length / max(width, height, 1))
        return CGSize(width: width * scale, height: height * scale)
    }
}
