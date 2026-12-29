/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

import SwiftUI

/// 加载网络图片, 加载前和失败时显示占位背景. 最近显示过的图片会立即显示.
struct RemoteImage: View {
    let url: String
    var isBlurred = false
    /// 图片较长的一边的最大像素数, 默认足够显示条目详情中的封面
    var maxPixelLength: CGFloat = 1080

    @State private var loaded: (key: RemoteImageKey, image: UIImage)?

    var body: some View {
        let key = RemoteImageKey(url: url, maxPixelLength: maxPixelLength)
        // task 在首次显示之后才执行, 因此在这里读取内存缓存, 避免闪现占位背景
        // 地址变化后, 例如条目详情中换成更清晰的封面时, 新的图片加载完成前保留之前的图片
        let image = loaded?.key == key ? loaded?.image : RemoteImageLoader.shared.cachedImage(key) ?? loaded?.image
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
    let url: String
    let maxPixelLength: CGFloat
}

/// 下载图片, 并缓存解码后的图片和下载的文件.
@MainActor
final class RemoteImageLoader {
    static let shared = RemoteImageLoader()

    /// 解码后的图片, 约 150 张封面. 系统内存不足时会自动清除
    private let images: NSCache<NSString, UIImage> = {
        let cache = NSCache<NSString, UIImage>()
        cache.totalCostLimit = 200 << 20
        return cache
    }()

    /// 与其他平台相同, 磁盘缓存为 100 MB, 按地址缓存, 不检查是否过期
    private let session: URLSession = {
        let configuration = URLSessionConfiguration.default
        configuration.urlCache = URLCache(
            memoryCapacity: 0,
            diskCapacity: 100 << 20,
            directory: URL.cachesDirectory.appending(path: "images")
        )
        configuration.requestCachePolicy = .returnCacheDataElseLoad
        return URLSession(configuration: configuration)
    }()

    private init() {}

    func cachedImage(_ key: RemoteImageKey) -> UIImage? { images.object(forKey: key.cacheKey) }

    /// - Returns: 加载失败时为 `nil`
    func image(_ key: RemoteImageKey) async -> UIImage? {
        if let image = cachedImage(key) { return image }
        guard let url = URL(string: key.url), let data = try? await data(from: url),
              let original = UIImage(data: data),
              let image = await original.byPreparingThumbnail(ofSize: original.size.fitting(key.maxPixelLength))
        else { return nil }
        let cost = image.cgImage.map { $0.bytesPerRow * $0.height } ?? 0
        images.setObject(image, forKey: key.cacheKey, cost: cost)
        return image
    }

    /// 下载图片文件, 优先使用磁盘缓存.
    func data(from url: URL) async throws -> Data {
        let (data, response) = try await session.data(from: url)
        if let response = response as? HTTPURLResponse, response.statusCode != 200 {
            throw URLError(.badServerResponse)
        }
        return data
    }
}

private extension RemoteImageKey {
    var cacheKey: NSString { "\(maxPixelLength) \(url)" as NSString }
}

extension CGSize {
    /// 按比例缩小到较长的一边不超过 `length`, 不放大.
    func fitting(_ length: CGFloat) -> CGSize {
        let scale = min(1, length / max(width, height, 1))
        return CGSize(width: width * scale, height: height * scale)
    }
}
