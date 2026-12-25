/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

import Foundation

/// App 写入, Top Shelf 扩展读取的内容. 两者在不同的进程中, 通过 App Group 共享.
struct TopShelfEntry: Codable, Equatable {
    let subjectID: Int32
    let episodeID: Int32
    let title: String
    /// 横幅图片. 没有时使用封面
    let backdropURL: String?
    let coverURL: String
    /// `0...1`
    let progress: Double
}

enum TopShelfStore {
    private static let key = "topShelfEntries"

    private static var defaults: UserDefaults? {
        (Bundle.main.object(forInfoDictionaryKey: "AppGroupID") as? String).flatMap(UserDefaults.init(suiteName:))
    }

    static var entries: [TopShelfEntry] {
        get {
            guard let data = defaults?.data(forKey: key) else { return [] }
            return (try? JSONDecoder().decode([TopShelfEntry].self, from: data)) ?? []
        }
        set { defaults?.set(try? JSONEncoder().encode(newValue), forKey: key) }
    }
}

/// 从 Top Shelf 打开 App 的链接: `animeko-tv://subject/<条目 ID>`, 直接播放时带有 `?episode=<剧集 ID>`.
struct SubjectLink {
    let subjectID: Int32
    let episodeID: Int32?

    init(subjectID: Int32, episodeID: Int32? = nil) {
        self.subjectID = subjectID
        self.episodeID = episodeID
    }

    init?(url: URL) {
        guard url.scheme == "animeko-tv", url.host() == "subject",
              let subjectID = Int32(url.lastPathComponent) else { return nil }
        let query = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems
        self.init(
            subjectID: subjectID,
            episodeID: query?.first { $0.name == "episode" }?.value.flatMap { Int32($0) }
        )
    }

    var url: URL {
        URL(string: "animeko-tv://subject/\(subjectID)" + (episodeID.map { "?episode=\($0)" } ?? ""))!
    }
}
