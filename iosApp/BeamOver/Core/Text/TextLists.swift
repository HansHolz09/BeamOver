import SwiftUI

/// Lists in the editor are plain line prefixes ("• ", "1. "), as `RichRuns` produces them for <ul>/<ol>.
enum ListKind {
    case bullet, numbered

    static func of(_ line: Substring) -> (kind: ListKind, prefix: Int, number: Int)? {
        if line.hasPrefix(bulletPrefix) { return (.bullet, bulletPrefix.count, 0) }
        let digits = line.prefix { $0.isASCII && $0.isNumber }
        guard (1...3).contains(digits.count), line.dropFirst(digits.count).hasPrefix(". "), let number = Int(digits) else { return nil }
        return (.numbered, digits.count + 2, number)
    }

    static let bulletPrefix = "• "
}

enum TextLists {
    /// In character offsets, the newline excluded.
    private struct Line {
        var start: Int
        var text: Substring
        var end: Int { start + text.count }
    }

    /// In character offsets of the text before any edit.
    private struct Edit {
        var at: Int
        var remove: Int
        var insert: String
    }

    static func kind(in text: AttributedString, selection: AttributedTextSelection) -> ListKind? {
        guard let cursor = start(of: selection, in: text) else { return nil }
        // Asked for on every keystroke: only the cursor's paragraph, and of that only its beginning.
        let before = text.characters[..<cursor]
        let start = before.lastIndex(where: \.isNewline).map { before.index(after: $0) } ?? before.startIndex
        let line = String(text.characters[start...].prefix(longestPrefix).prefix { !$0.isNewline })
        return ListKind.of(line[...])?.kind
    }

    /// "123. " is the longest prefix `ListKind.of` knows.
    private static let longestPrefix = 5

    /// Cheap, unlike `handleReturn`, which only needs to look at the edit if this is so.
    static func isAfterLineBreak(_ text: AttributedString, _ selection: AttributedTextSelection) -> Bool {
        guard let cursor = start(of: selection, in: text), cursor > text.startIndex else { return false }
        return text.characters[text.characters.index(before: cursor)].isNewline
    }

    private static func start(of selection: AttributedTextSelection, in text: AttributedString) -> AttributedString.Index? {
        switch selection.indices(in: text) {
        case .insertionPoint(let index): index
        case .ranges(let ranges): ranges.ranges.first?.lowerBound ?? text.startIndex
        }
    }

    /// Back into plain paragraphs when all touched ones already are `kind`.
    static func toggle(_ kind: ListKind, text: inout AttributedString, selection: inout AttributedTextSelection) {
        let (lower, upper) = offsets(of: selection, in: text)
        let all = lines(of: text)
        var touched = all.filter { line in
            lower == upper ? line.start <= lower && lower <= line.end : line.start < upper && lower <= line.end
        }
        if touched.count > 1 { touched = touched.filter { !$0.text.isEmpty } }
        guard !touched.isEmpty else { return }
        let removing = touched.allSatisfy { ListKind.of($0.text)?.kind == kind }
        var edits: [Edit] = []
        for line in touched {
            let existing = ListKind.of(line.text)
            let prefix = removing ? "" : (kind == .bullet ? ListKind.bulletPrefix : "1. ")
            edits.append(Edit(at: line.start, remove: existing?.prefix ?? 0, insert: prefix))
        }
        apply(edits, to: &text, selection: &selection, lower: lower, upper: upper)
        renumber(&text, selection: &selection)
    }

    /// Continues a list after Return, or ends it when Return was pressed on an empty item. `old` is the text before the edit.
    @discardableResult
    static func handleReturn(old: AttributedString, text: inout AttributedString, selection: inout AttributedTextSelection) -> Bool {
        let before = Array(old.characters)
        let after = Array(text.characters)
        guard after.count == before.count + 1 else { return false }
        var common = 0
        while common < before.count, before[common] == after[common] { common += 1 }
        guard after[common].isNewline, Array(after[(common + 1)...]) == Array(before[common...]) else { return false }
        // In a run of line breaks any spot gives the same text: prefer the cursor.
        var earliest = common
        while earliest > 0, after[earliest - 1] == after[common] { earliest -= 1 }
        let (cursor, cursorEnd) = offsets(of: selection, in: text)
        var at = earliest
        if cursor == cursorEnd, cursor - 1 >= earliest, cursor - 1 <= common { at = cursor - 1 }

        var start = at
        while start > 0, !after[start - 1].isNewline { start -= 1 }
        let line = String(after[start..<at])
        guard let item = ListKind.of(line[...]) else { return false }
        let lower = at + 1
        var end = at + 1
        while end < after.count, !after[end].isNewline { end += 1 }
        if line.count == item.prefix && end == at + 1 {
            // Drops the prefix and the new line break.
            apply([Edit(at: start, remove: item.prefix + 1, insert: "")], to: &text, selection: &selection, lower: lower, upper: lower)
        } else {
            let prefix = item.kind == .bullet ? ListKind.bulletPrefix : "\(item.number + 1). "
            apply([Edit(at: lower, remove: 0, insert: prefix)], to: &text, selection: &selection, lower: lower, upper: lower)
        }
        renumber(&text, selection: &selection)
        return true
    }

    private static func renumber(_ text: inout AttributedString, selection: inout AttributedTextSelection) {
        var edits: [Edit] = []
        var next = 1
        for line in lines(of: text) {
            guard let item = ListKind.of(line.text), item.kind == .numbered else { next = 1; continue }
            if item.number != next { edits.append(Edit(at: line.start, remove: item.prefix, insert: "\(next). ")) }
            next += 1
        }
        guard !edits.isEmpty else { return }
        let (lower, upper) = offsets(of: selection, in: text)
        apply(edits, to: &text, selection: &selection, lower: lower, upper: upper)
    }

    /// Back to front, moving the selection along.
    private static func apply(_ edits: [Edit], to text: inout AttributedString, selection: inout AttributedTextSelection, lower: Int, upper: Int) {
        func moved(_ offset: Int) -> Int {
            var result = offset
            for edit in edits where edit.at <= offset {
                if offset < edit.at + edit.remove {
                    result += edit.at + edit.insert.count - offset // inside a removed prefix: after the new one
                } else {
                    result += edit.insert.count - edit.remove
                }
            }
            return result
        }
        for edit in edits.sorted(by: { $0.at > $1.at }) {
            let from = index(edit.at, in: text)
            let to = index(edit.at + edit.remove, in: text)
            text.replaceSubrange(from..<to, with: AttributedString(edit.insert))
        }
        let newLower = index(moved(lower), in: text)
        let newUpper = index(moved(upper), in: text)
        selection = newLower == newUpper ? AttributedTextSelection(insertionPoint: newLower) : AttributedTextSelection(range: newLower..<newUpper)
    }

    private static func lines(of text: AttributedString) -> [Line] {
        let string = String(text.characters)
        var result: [Line] = []
        var start = 0
        for piece in string.split(omittingEmptySubsequences: false, whereSeparator: \.isNewline) {
            result.append(Line(start: start, text: piece))
            start += piece.count + 1
        }
        return result
    }

    private static func offsets(of selection: AttributedTextSelection, in text: AttributedString) -> (Int, Int) {
        let chars = text.characters
        switch selection.indices(in: text) {
        case .insertionPoint(let index):
            let offset = chars.distance(from: chars.startIndex, to: index)
            return (offset, offset)
        case .ranges(let ranges):
            guard let first = ranges.ranges.first, let last = ranges.ranges.last else { return (0, 0) }
            return (chars.distance(from: chars.startIndex, to: first.lowerBound), chars.distance(from: chars.startIndex, to: last.upperBound))
        }
    }

    private static func index(_ offset: Int, in text: AttributedString) -> AttributedString.Index {
        let chars = text.characters
        return chars.index(chars.startIndex, offsetBy: min(max(0, offset), chars.count))
    }
}
