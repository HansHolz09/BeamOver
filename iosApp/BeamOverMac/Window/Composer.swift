import AppKit
import SwiftUI
import UniformTypeIdentifiers

/// Outside the view, because the menu commands and drops onto the window fill it too.
@MainActor
@Observable
final class Composer {
    var mode = ComposeMode.first
    var text = AttributedString()
    var selection = AttributedTextSelection()
    var files: [OutgoingFile] = []

    func content(in context: Font.Context) -> OutgoingContent {
        mode == .text ? .text(text, context) : .files(files)
    }

    func setText(_ value: AttributedString) {
        var value = value
        BeamOverTextFormatting().constrain(&value)
        text = value
        selection = AttributedTextSelection()
        withMotion(.smooth) { mode = .text }
    }

    func append(_ value: AttributedString) {
        setText(text.characters.isEmpty ? value : text + AttributedString("\n") + value)
    }

    /// Said once by whichever main window shows it.
    var notice: String?

    func add(_ urls: [URL]) {
        let (files, folders) = OutgoingFile.files(at: urls)
        add(files)
        notice = L10n.folders(folders, besideFiles: !files.isEmpty)
    }

    func add(_ new: [OutgoingFile]) {
        guard !new.isEmpty else { return }
        withMotion(.smooth) {
            files.append(contentsOf: new.filter { added in !files.contains { $0.url == added.url } })
            mode = .files
        }
    }

    func chooseFiles() {
        let panel = NSOpenPanel()
        panel.allowsMultipleSelection = true
        panel.canChooseDirectories = false
        panel.canChooseFiles = true
        panel.prompt = String(localized: "Choose", comment: "Button of the file panel: takes the selected files into the composer")
        guard panel.runModal() == .OK else { return }
        add(panel.urls.compactMap(OutgoingFile.init(url:)))
    }

    func pasteFromPasteboard() { take(from: .general) }

    /// Also takes the Services pasteboard.
    func take(from board: NSPasteboard) {
        let content = DropContent(board)
        notice = content.folderNotice
        if !content.files.isEmpty { return add(content.files) }
        if let text = content.text { setText(text) }
    }
}

/// Richest flavor first, with BeamOver's own HTML parser (no WebKit).
enum PasteboardText {
    static func read(_ board: NSPasteboard) -> AttributedString? {
        if let html = board.string(forType: .html), let text = RichTextBridge.plausible(RichTextBridge.attributed(html: html)) {
            return text
        }
        for (type, uti) in [(NSPasteboard.PasteboardType.rtfd, UTType.flatRTFD), (.rtf, .rtf)] {
            if let data = board.data(forType: type), let text = RichTextBridge.attributed(richData: data, type: uti) { return text }
        }
        return board.string(forType: .string).flatMap { RichTextBridge.plausible(AttributedString($0)) }
    }
}

extension DropContent {
    init(_ board: NSPasteboard) {
        let urls = board.readObjects(forClasses: [NSURL.self], options: [.urlReadingFileURLsOnly: true]) as? [URL] ?? []
        let (files, folders) = OutgoingFile.files(at: urls)
        self.init(files: files, text: files.isEmpty && folders == 0 ? PasteboardText.read(board) : nil, folders: folders)
    }
}
