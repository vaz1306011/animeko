/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

import AnimekoKit
import TVServices

/// 把可以继续看的条目写入 Top Shelf.
@MainActor
final class TopShelfPublisher {
    private let application: TvApplication
    private var observer: TvTopShelfObserver?

    init(application: TvApplication) {
        self.application = application
    }

    func start() {
        guard observer == nil else { return }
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
}
