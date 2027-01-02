import SwiftUI

/// The cursor or selection in the composer's text. SwiftUI's own from iOS 26 and macOS 26 on; before them,
/// `RichTextView` works with character offsets.
struct TextCursor {
    /// An `AttributedTextSelection`, which a stored property can't name.
    private var system: Any?
    /// In character offsets. Nil is the end of the text.
    private var range: Range<Int>?
    /// Of what is typed next. Nil follows the text around the cursor.
    private var style: AttributeContainer?

    init() {
        if #available(iOS 26.0, macOS 26.0, *) { system = AttributedTextSelection() }
    }

    init(_ range: Range<Int>, style: AttributeContainer) {
        self.range = range
        self.style = style
    }

    @available(iOS 26.0, macOS 26.0, *)
    var selection: AttributedTextSelection {
        get { system as? AttributedTextSelection ?? AttributedTextSelection() }
        set { system = newValue }
    }

    func isEmpty(in text: AttributedString) -> Bool {
        if #available(iOS 26.0, macOS 26.0, *) {
            if case .insertionPoint = selection.indices(in: text) { true } else { false }
        } else {
            offsets(in: text).isEmpty
        }
    }

    func start(in text: AttributedString) -> AttributedString.Index {
        if #available(iOS 26.0, macOS 26.0, *) {
            switch selection.indices(in: text) {
            case .insertionPoint(let index): index
            case .ranges(let ranges): ranges.ranges.first?.lowerBound ?? text.startIndex
            }
        } else {
            range.map { text.index(atCharacter: $0.lowerBound) } ?? text.endIndex
        }
    }

    func offsets(in text: AttributedString) -> Range<Int> {
        let chars = text.characters
        if #available(iOS 26.0, macOS 26.0, *) {
            switch selection.indices(in: text) {
            case .insertionPoint(let index):
                let offset = chars.distance(from: chars.startIndex, to: index)
                return offset..<offset
            case .ranges(let ranges):
                guard let first = ranges.ranges.first, let last = ranges.ranges.last else { return 0..<0 }
                return chars.distance(from: chars.startIndex, to: first.lowerBound)..<chars.distance(from: chars.startIndex, to: last.upperBound)
            }
        } else {
            let count = chars.count
            return (range ?? count..<count).clamped(to: 0..<count)
        }
    }

    mutating func select(_ offsets: Range<Int>, in text: AttributedString) {
        if #available(iOS 26.0, macOS 26.0, *) {
            let lower = text.index(atCharacter: offsets.lowerBound), upper = text.index(atCharacter: offsets.upperBound)
            selection = lower == upper ? AttributedTextSelection(insertionPoint: lower) : AttributedTextSelection(range: lower..<upper)
        } else {
            range = offsets
            style = nil
        }
    }

    func typingAttributes(in text: AttributedString) -> AttributeContainer {
        if #available(iOS 26.0, macOS 26.0, *) { return selection.typingAttributes(in: text) }
        if let style { return style }
        let start = start(in: text)
        guard isEmpty(in: text), start > text.startIndex else { return start < text.endIndex ? text.runs[start].attributes : AttributeContainer() }
        return text.runs[text.characters.index(before: start)].attributes
    }

    /// Of the selected text, or of what is typed next.
    mutating func transformAttributes(in text: inout AttributedString, _ change: (inout AttributeContainer) -> Void) {
        if #available(iOS 26.0, macOS 26.0, *) { return text.transformAttributes(in: &selection) { change(&$0) } }
        var typed = typingAttributes(in: text)
        change(&typed)
        style = typed
        let offsets = offsets(in: text)
        guard !offsets.isEmpty else { return }
        let selected = text.index(atCharacter: offsets.lowerBound)..<text.index(atCharacter: offsets.upperBound)
        var changed = AttributedString()
        for run in text[selected].runs {
            var attributes = run.attributes
            change(&attributes)
            changed.append(AttributedString(String(text[run.range].characters), attributes: attributes))
        }
        text.replaceSubrange(selected, with: changed)
        range = offsets
    }
}

extension AttributedString {
    func index(atCharacter offset: Int) -> Index {
        characters.index(startIndex, offsetBy: min(max(0, offset), characters.count))
    }
}
