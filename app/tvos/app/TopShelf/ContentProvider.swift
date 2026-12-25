/*
 * Copyright (C) 2024-2026 OpenAni and contributors.
 *
 * 此源代码的使用受 GNU AFFERO GENERAL PUBLIC LICENSE version 3 许可证的约束, 可以在以下链接找到该许可证.
 * Use of this source code is governed by the GNU AGPLv3 license, which can be found at the following link.
 *
 * https://github.com/open-ani/ani/blob/main/LICENSE
 */

import TVServices

/// App 位于主屏幕第一行并被选中时, 在屏幕上方显示可以继续看的条目.
final class ContentProvider: TVTopShelfContentProvider {
    override func loadTopShelfContent() async -> (any TVTopShelfContent)? {
        let entries = TopShelfStore.entries
        // 没有内容时系统会显示静态的 Top Shelf 图片
        guard !entries.isEmpty else { return nil }
        let collection = TVTopShelfItemCollection(items: entries.map(makeItem))
        collection.title = "继续观看"
        return TVTopShelfSectionedContent(sections: [collection])
    }

    private func makeItem(_ entry: TopShelfEntry) -> TVTopShelfSectionedItem {
        let item = TVTopShelfSectionedItem(identifier: String(entry.subjectID))
        item.title = entry.title
        item.imageShape = entry.backdropURL == nil ? .poster : .hdtv
        item.setImageURL(URL(string: entry.backdropURL ?? entry.coverURL), for: [.screenScale1x, .screenScale2x])
        item.playbackProgress = entry.progress
        item.displayAction = TVTopShelfAction(url: SubjectLink(subjectID: entry.subjectID).url)
        item.playAction = TVTopShelfAction(
            url: SubjectLink(subjectID: entry.subjectID, episodeID: entry.episodeID).url
        )
        return item
    }
}
