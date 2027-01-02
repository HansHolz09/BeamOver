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

    static func kind(in text: AttributedString, selection: TextCursor) -> ListKind? {
        let cursor = selection.start(in: text)
        // Asked for on every keystroke: only the cursor's paragraph, and of that only its beginning.
        let before = text.characters[..<cursor]
        let start = before.lastIndex(where: \.isNewline).map { before.index(after: $0) } ?? before.startIndex
        let line = String(text.characters[start...].prefix(longestPrefix).prefix { !$0.isNewline })
        return ListKind.of(line[...])?.kind
    }

    /// "123. " is the longest prefix `ListKind.of` knows.
    private static let longestPrefix = 5

    /// Cheap, unlike `handleReturn`, which only needs to look at the edit if this is so.
    static func isAfterLineBreak(_ text: AttributedString, _ selection: TextCursor) -> Bool {
        let cursor = selection.start(in: text)
        guard cursor > text.startIndex else { return false }
        return text.characters[text.characters.index(before: cursor)].isNewline
    }

    /// Back into plain paragraphs when all touched ones already are `kind`.
    static func toggle(_ kind: ListKind, text: inout AttributedString, selection: inout TextCursor) {
        let selected = selection.offsets(in: text)
        let (lower, upper) = (selected.lowerBound, selected.upperBound)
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
    static func handleReturn(old: AttributedString, text: inout AttributedString, selection: inout TextCursor) -> Bool {
        let before = Array(old.characters)
        let after = Array(text.characters)
        guard after.count == before.count + 1 else { return false }
        var common = 0
        while common < before.count, before[common] == after[common] { common += 1 }
        guard after[common].isNewline, Array(after[(common + 1)...]) == Array(before[common...]) else { return false }
        // In a run of line breaks any spot gives the same text: prefer the cursor.
        var earliest = common
        while earliest > 0, after[earliest - 1] == after[common] { earliest -= 1 }
        let selected = selection.offsets(in: text)
        var at = earliest
        if selected.isEmpty, selected.lowerBound - 1 >= earliest, selected.lowerBound - 1 <= common { at = selected.lowerBound - 1 }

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

    private static func renumber(_ text: inout AttributedString, selection: inout TextCursor) {
        var edits: [Edit] = []
        var next = 1
        for line in lines(of: text) {
            guard let item = ListKind.of(line.text), item.kind == .numbered else { next = 1; continue }
            if item.number != next { edits.append(Edit(at: line.start, remove: item.prefix, insert: "\(next). ")) }
            next += 1
        }
        guard !edits.isEmpty else { return }
        let selected = selection.offsets(in: text)
        apply(edits, to: &text, selection: &selection, lower: selected.lowerBound, upper: selected.upperBound)
    }

    /// Back to front, moving the selection along.
    private static func apply(_ edits: [Edit], to text: inout AttributedString, selection: inout TextCursor, lower: Int, upper: Int) {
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
            let from = text.index(atCharacter: edit.at)
            let to = text.index(atCharacter: edit.at + edit.remove)
            text.replaceSubrange(from..<to, with: AttributedString(edit.insert))
        }
        selection.select(moved(lower)..<moved(upper), in: text)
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
}
