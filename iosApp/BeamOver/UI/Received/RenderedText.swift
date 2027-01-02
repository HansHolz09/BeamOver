import SwiftUI

/// So scrolling never re-parses HTML.
@MainActor
enum RenderedText {
    private static var cache: [String: AttributedString] = [:]
    private static let maxCached = 200
    /// As on Android: a text of hundreds of thousands of lines takes too long to lay out.
    private static let maxLines = 2_000
    private static let charactersPerCardLine = 700

    /// With `lines`, for a card: a little more than it shows, as Text measures all it is given.
    static func of(_ item: ReceivedItem, lines: Int? = nil) -> AttributedString {
        let key = "\(lines ?? 0)/\(item.id)"
        if let hit = cache[key] { return hit }
        let whole = item.html.map(RichTextBridge.attributed(html:)) ?? AttributedString(item.plain ?? "")
        let rendered = cut(whole, lines: lines)
        if cache.count >= maxCached { cache = [:] }
        cache[key] = rendered
        return rendered
    }

    private static func cut(_ text: AttributedString, lines: Int?) -> AttributedString {
        let maxLines = lines.map { $0 + 1 } ?? maxLines
        let maxCharacters = lines.map { $0 * charactersPerCardLine } ?? .max
        var (breaks, characters) = (0, 0)
        let end = text.characters.indices.first { index in
            characters += 1
            if text.characters[index].isNewline { breaks += 1 }
            return breaks == maxLines || characters > maxCharacters
        }
        return end.map { AttributedString(text[..<$0]) + AttributedString("\n…") } ?? text
    }
}
