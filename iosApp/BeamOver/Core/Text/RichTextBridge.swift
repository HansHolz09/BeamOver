import SwiftUI
import UniformTypeIdentifiers
import BeamOverCore

private typealias FontKey = AttributeScopes.SwiftUIAttributes.FontAttribute
private typealias UnderlineKey = AttributeScopes.SwiftUIAttributes.UnderlineStyleAttribute
private typealias StrikeKey = AttributeScopes.SwiftUIAttributes.StrikethroughStyleAttribute
private typealias LinkKey = AttributeScopes.FoundationAttributes.LinkAttribute

/// Between SwiftUI's `AttributedString` and BeamOver's HTML subset, without foreign fonts and sizes.
enum RichTextBridge {
    /// Never use NSAttributedString's HTML importer: it runs WebKit in a nested run loop and can wedge SwiftUI on the main thread.
    static func attributed(html: String) -> AttributedString {
        var result = AttributedString()
        for run in RichRuns.shared.parse(html: html) {
            var piece = AttributedString(run.text)
            if let font = font(bold: run.bold, italic: run.italic) { piece[FontKey.self] = font }
            if run.underline { piece[UnderlineKey.self] = .single }
            if run.strike { piece[StrikeKey.self] = .single }
            if let link = run.link, let url = URL(string: link) { piece[LinkKey.self] = url }
            result.append(piece)
        }
        return result
    }

    /// Before 26 a font doesn't say what it is, but all fonts in BeamOver's texts are made by `font(bold:italic:)`.
    static func traits(of font: Font, in context: Font.Context) -> (bold: Bool, italic: Bool) {
        if #available(iOS 26.0, macOS 26.0, *) {
            let resolved = font.resolve(in: context)
            return (resolved.isBold, resolved.isItalic)
        }
        for (bold, italic) in [(true, false), (false, true), (true, true)] where font == self.font(bold: bold, italic: italic) { return (bold, italic) }
        return (false, false)
    }

    /// Nil is the plain body font.
    static func font(bold: Bool, italic: Bool) -> Font? {
        guard bold || italic else { return nil }
        var font = Font.body
        if bold { font = font.bold() }
        if italic { font = font.italic() }
        return font
    }

    /// For the RTF flavor on the clipboard and in a drag.
    static func nsAttributed(html: String) -> NSAttributedString {
        let base = PlatformFont.body
        let result = NSMutableAttributedString()
        for run in RichRuns.shared.parse(html: html) {
            let font = base.adding(bold: run.bold, italic: run.italic)
            var attributes: [NSAttributedString.Key: Any] = [.font: font]
            if run.underline { attributes[.underlineStyle] = NSUnderlineStyle.single.rawValue }
            if run.strike { attributes[.strikethroughStyle] = NSUnderlineStyle.single.rawValue }
            if let link = run.link, let url = URL(string: link) { attributes[.link] = url }
            result.append(NSAttributedString(string: run.text, attributes: attributes))
        }
        return result
    }

    /// RTF must really start like RTF: UIKit's reader takes anything else as Mac Roman plain text.
    static func attributed(richData data: Data, type: UTType) -> AttributedString? {
        let documentType: NSAttributedString.DocumentType
        if type.conforms(to: .flatRTFD) {
            documentType = .rtfd
        } else if type.conforms(to: .rtf), data.starts(with: Array("{\\rtf".utf8)) {
            documentType = .rtf
        } else {
            return nil
        }
        guard let ns = try? NSAttributedString(data: data, options: [.documentType: documentType], documentAttributes: nil) else { return nil }
        return plausible(normalize(ns))
    }

    /// Nil for what is obviously not text: a binary property list, NUL bytes or characters from a wrong encoding.
    static func plausible(_ text: AttributedString) -> AttributedString? {
        let string = String(text.characters)
        guard !string.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, !string.hasPrefix("bplist"),
              !string.contains("\u{0}"), !string.contains("\u{FFFD}") else { return nil }
        return text
    }

    static func normalize(_ ns: NSAttributedString) -> AttributedString {
        var result = AttributedString()
        ns.enumerateAttributes(in: NSRange(location: 0, length: ns.length)) { attributes, range, _ in
            // Attachment placeholders (images in RTFD) have no text.
            let string = ns.attributedSubstring(from: range).string
                .replacingOccurrences(of: "\u{2028}", with: "\n")
                .replacingOccurrences(of: "\u{FFFC}", with: "")
            var piece = AttributedString(string)
            let font = attributes[.font] as? PlatformFont
            if let font = Self.font(bold: font?.isBold ?? false, italic: font?.isItalic ?? false) { piece[FontKey.self] = font }
            if let underline = attributes[.underlineStyle] as? Int, underline != 0 { piece[UnderlineKey.self] = .single }
            if let strike = attributes[.strikethroughStyle] as? Int, strike != 0 { piece[StrikeKey.self] = .single }
            if let url = attributes[.link] as? URL { piece[LinkKey.self] = url }
            else if let string = attributes[.link] as? String, let url = URL(string: string) { piece[LinkKey.self] = url }
            result.append(piece)
        }
        while let last = result.characters.last, last.isNewline { result.characters.removeLast() }
        return result
    }

    static func plain(_ text: AttributedString) -> String { String(text.characters) }

    /// Nil if the text carries no formatting. List prefixes become <ul>/<ol>, so the Android editor shows real lists.
    static func html(_ text: AttributedString, context: Font.Context) -> String? {
        var html = ""
        var formatted = false
        var openList: ListKind?
        let paragraphs = paragraphs(of: text)
        for (i, paragraph) in paragraphs.enumerated() {
            let item = ListKind.of(Substring(String(paragraph.characters)))
            if openList != item?.kind, let open = openList {
                html += open == .bullet ? "</ul>" : "</ol>"
                openList = nil
            }
            if let item {
                if openList == nil {
                    html += item.kind == .bullet ? "<ul>" : "<ol>"
                    openList = item.kind
                }
                let body = paragraph.characters.index(paragraph.startIndex, offsetBy: item.prefix)
                html += "<li>\(inline(paragraph[body..<paragraph.endIndex], context: context, formatted: &formatted))</li>"
                formatted = true
            } else {
                let content = inline(paragraph, context: context, formatted: &formatted)
                html += content
                // A list starts on a new line by itself; only a blank paragraph before it needs a <br>.
                if i + 1 < paragraphs.count {
                    let next = ListKind.of(Substring(String(paragraphs[i + 1].characters)))
                    if next == nil || content.isEmpty { html += "<br>" }
                }
            }
        }
        if let open = openList { html += open == .bullet ? "</ul>" : "</ol>" }
        return formatted ? html : nil
    }

    private static func paragraphs(of text: AttributedString) -> [AttributedSubstring] {
        var result: [AttributedSubstring] = []
        var start = text.startIndex
        var index = text.startIndex
        while index < text.endIndex {
            let next = text.characters.index(after: index)
            if text.characters[index].isNewline {
                result.append(text[start..<index])
                start = next
            }
            index = next
        }
        result.append(text[start..<text.endIndex])
        return result
    }

    private static func inline(_ text: AttributedSubstring, context: Font.Context, formatted: inout Bool) -> String {
        var html = ""
        for run in text.runs {
            var piece = RichText.shared.escape(text: String(text[run.range].characters))
            var bold = false, italic = false
            if let font = run[FontKey.self] {
                (bold, italic) = traits(of: font, in: context)
            }
            if run[StrikeKey.self] != nil { piece = "<s>\(piece)</s>"; formatted = true }
            if run[UnderlineKey.self] != nil { piece = "<u>\(piece)</u>"; formatted = true }
            if italic { piece = "<i>\(piece)</i>"; formatted = true }
            if bold { piece = "<b>\(piece)</b>"; formatted = true }
            if let url = run[LinkKey.self] {
                piece = "<a href=\"\(RichText.shared.escape(text: url.absoluteString))\">\(piece)</a>"
                formatted = true
            }
            html += piece
        }
        return html
    }

    @MainActor
    static func copy(plain: String, html: String?) {
        var flavors: [(UTType, Any)] = []
        if let html {
            flavors.append((.html, html))
            if let rtf = rtf(html: html) { flavors.append((.rtf, rtf)) }
        }
        flavors.append((.utf8PlainText, plain))
        Pasteboard.write(flavors)
    }

    /// For a drag. RTF comes first: it carries its encoding, which other apps would have to guess for the HTML.
    static func provider(plain: String, html: String?) -> NSItemProvider {
        let provider = NSItemProvider()
        func offer(_ type: UTType, _ data: @escaping @Sendable () -> Data?) {
            provider.registerDataRepresentation(for: type, visibility: .all) { done in
                done(data(), nil)
                return nil
            }
        }
        if let html {
            if let rtf = rtf(html: html) { offer(.rtf) { rtf } }
            offer(.html) { Data(html.utf8) }
        }
        offer(.utf8PlainText) { Data(plain.utf8) }
        return provider
    }

    private static func rtf(html: String) -> Data? {
        let text = nsAttributed(html: html)
        return try? text.data(from: NSRange(location: 0, length: text.length), documentAttributes: [.documentType: NSAttributedString.DocumentType.rtf])
    }

    static func load(from providers: [NSItemProvider]) async -> AttributedString? {
        guard let provider = providers.first else { return nil }
        return await text(from: provider)
    }

    /// UIKit's archived NSAttributedString, as apps put it on the pasteboard and into the share sheet.
    static let archivedAttributedString = UTType("com.apple.uikit.attributedstring")

    /// A drop's text, loading at once in all flavors `text(from:)` may read, while the drop is being handled.
    static func begin(_ provider: NSItemProvider) -> NSItemProvider {
        let begun = NSItemProvider()
        let wanted = [UTType.html, archivedAttributedString, .flatRTFD, .rtfd, .rtf, .plainText, .url].compactMap(\.self)
        for type in provider.registeredContentTypes where wanted.contains(where: type.conforms) {
            let data = Pending<Data>()
            _ = provider.loadDataRepresentation(for: type) { value, error in
                data.finish(value.map { .success($0) } ?? .failure(error ?? CocoaError(.fileReadUnknown)))
            }
            begun.registerDataRepresentation(for: type, visibility: .ownProcess) { done in
                Task { do { done(try await data.value(), nil) } catch { done(nil, error) } }
                return nil
            }
        }
        return begun
    }

    /// Richest flavor first. A result that doesn't look like text lets the next flavor try.
    static func text(from provider: NSItemProvider) async -> AttributedString? {
        let types = provider.registeredContentTypes
        func offers(_ type: UTType?) -> Bool { type.map { type in types.contains { $0.conforms(to: type) } } ?? false }

        if offers(.html), let data = await loadData(provider, .html), let html = String(data: data, encoding: .utf8),
           let text = plausible(attributed(html: html)) {
            return text
        }
        #if os(iOS)
        // An HTML-only provider would start WebKit off the main thread. AppKit can't load NSAttributedString from a provider.
        if offers(archivedAttributedString) || offers(.flatRTFD) || offers(.rtfd) || offers(.rtf),
           let value = await loadObject(provider, NSAttributedString.self), let text = plausible(normalize(value)) {
            return text
        }
        #endif
        for type in [UTType.flatRTFD, .rtf] where offers(type) {
            if let data = await loadData(provider, type), let text = attributed(richData: data, type: type) { return text }
        }
        if offers(.plainText), let value = await loadObject(provider, NSString.self),
           let text = plausible(AttributedString(value as String)) {
            return text
        }
        if let url = await loadObject(provider, NSURL.self).map({ $0 as URL }), !url.isFileURL {
            return AttributedString(url.absoluteString)
        }
        return nil
    }

    private static func loadObject<T: NSItemProviderReading>(_ provider: NSItemProvider, _ type: T.Type) async -> T? {
        guard provider.canLoadObject(ofClass: type) else { return nil }
        return await withCheckedContinuation { continuation in
            _ = provider.loadObject(ofClass: type) { value, _ in continuation.resume(returning: value as? T) }
        }
    }

    private static func loadData(_ provider: NSItemProvider, _ type: UTType) async -> Data? {
        await withCheckedContinuation { continuation in
            _ = provider.loadDataRepresentation(for: type) { data, _ in continuation.resume(returning: data) }
        }
    }
}
