/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

import AnimekoKit
import BackgroundTasks
import OSLog
import TVServices

/// 把可以继续看的条目写入 Top Shelf. App 在后台时由系统不定期唤醒并更新.
@MainActor
final class TopShelfPublisher {
    /// 与 `AnimekoTV-Info.plist` 中的 `BGTaskSchedulerPermittedIdentifiers` 相同
    nonisolated static let refreshTaskID = "org.openani.animeko.tvos.refresh-top-shelf"

    private let observer: TvTopShelfObserver

    init(application: TvApplication) {
        observer = TvTopShelfObserver(application: application) { items in
            let entries = items.map { item in
                TopShelfEntry(
                    subjectID: item.history.subject.id,
                    episodeID: item.history.episodeId,
                    title: "\(item.history.subject.name)  第 \(item.history.episodeSort) 话",
                    backdropURL: item.backdropUrl,
                    coverURL: item.history.subject.imageUrl,
                    progress: Double(item.history.progress)
                )
            }
            guard entries != TopShelfStore.entries else { return }
            TopShelfStore.entries = entries
            TVTopShelfContentProvider.topShelfContentDidChange()
        }
    }

    /// 从服务器更新并写入. 最多执行 25 秒.
    func refresh() async {
        await withCheckedContinuation { continuation in
            observer.refresh { continuation.resume() }
        }
    }

    /// 请求系统在之后唤醒 App. 每次唤醒后需要重新请求. 实际时间由系统决定, 通常更晚.
    nonisolated static func scheduleRefresh() {
        let request = BGAppRefreshTaskRequest(identifier: refreshTaskID)
        request.earliestBeginDate = Date(timeIntervalSinceNow: 15 * 60)
        do {
            try BGTaskScheduler.shared.submit(request)
        } catch {
            // 用户关闭了后台刷新时也会失败
            Logger(subsystem: "org.openani.animeko.tvos", category: "TopShelf")
                .warning("Failed to schedule refresh: \(error)")
        }
    }
}
