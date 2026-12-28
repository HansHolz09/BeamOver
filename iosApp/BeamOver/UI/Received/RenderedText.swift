import SwiftUI

/// So scrolling never re-parses HTML.
@MainActor
enum RenderedText {
    private static var cache: [String: AttributedString] = [:]

    static func of(_ item: ReceivedItem) -> AttributedString {
        if let html = item.html {
            if let hit = cache[item.id] { return hit }
            let rendered = RichTextBridge.attributed(html: html)
            cache[item.id] = rendered
            return rendered
        }
        return AttributedString(item.plain ?? "")
    }
}
