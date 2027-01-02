import SwiftUI
import PhotosUI
import UniformTypeIdentifiers
import BeamOverCore

private typealias FontKey = AttributeScopes.SwiftUIAttributes.FontAttribute
private typealias UnderlineKey = AttributeScopes.SwiftUIAttributes.UnderlineStyleAttribute
private typealias StrikeKey = AttributeScopes.SwiftUIAttributes.StrikethroughStyleAttribute

struct ComposerView: View {
    private static let cardPadding: CGFloat = 16
    private static let editorPadding: CGFloat = 10
    /// On a Mac the card is then about as high as with the text tab, and the window, which opens as high as
    /// its content, has room for both.
    #if os(macOS)
    private static let emptyFiles: CGFloat = 184
    #else
    private static let emptyFiles: CGFloat = 80
    #endif
    private static let editorHeight: CGFloat = 160
    private static let rowSpacing: CGFloat = 6

    @Binding var mode: ComposeMode
    @Binding var text: AttributedString
    @Binding var selection: TextCursor
    @Binding var files: [OutgoingFile]
    var notify: (String) -> Void = { _ in }
    #if os(iOS)
    var keyboardUp = false
    /// How far down the clock beside the content covers it (iPhone Duo).
    var covered: CGFloat = 0
    /// Scrolls the page with the editor (`editorPage`) into view.
    var reveal: () -> Void = {}
    static let editorPage = "composer.text"
    #endif

    @AppStorage(ComposeMode.textFirstKey) private var textFirst = false
    @State private var importing = false
    @State private var photoItems: [PhotosPickerItem] = []
    @FocusState private var editorFocused: Bool
    /// The same of `RichTextView`, which SwiftUI's focus doesn't know.
    @State private var richEditorFocused = false
    #if os(iOS)
    @State private var keyboardRoom: KeyboardRoom?
    @State private var keyboardBarTop = CGFloat.infinity
    @Environment(\.verticalSizeClass) private var verticalSizeClass
    private var formatsOnKeyboard: Bool { keyboardRoom.map { !$0.formatsFit } ?? false }
    private var hidesTitle: Bool {
        // Before, hiding it changes the very room this depends on, and it would come and go without end.
        if #available(iOS 26.0, *) { formatsOnKeyboard && verticalSizeClass == .compact } else { false }
    }
    private var barRoom: CGFloat {
        // `RichTextView`'s bar is part of the keyboard.
        guard #available(iOS 26.0, *), formatsOnKeyboard, let keyboardRoom else { return 0 }
        return keyboardRoom.overlap(barTop: keyboardBarTop) + 8
    }
    /// From iOS 26 on the system keeps one itself.
    private var gapAboveKeyboard: CGFloat {
        if #available(iOS 26.0, *) { 0 } else { keyboardRoom == nil ? 0 : 10 }
    }
    #endif

    private var sendHint: Text {
        #if os(iOS)
        Text("Tap a device to send.")
        #else
        Text("Click a device to send.")
        #endif
    }

    var body: some View {
        VStack(spacing: 14) {
            Picker("Content", selection: $mode.animation(Motion.reduced(.smooth(duration: 0.4)))) {
                if textFirst { textTab }
                (files.isEmpty ? Text("Files", comment: "Composer mode: send files") : Text("Files (\(files.count))", comment: "Composer mode: send files; %lld is how many are chosen")).tag(ComposeMode.files)
                if !textFirst { textTab }
            }
            .pickerStyle(.segmented)
            // Animated, the system lets a segment's new title fly in from its corner.
            .transaction(value: files.count) { $0.animation = nil }
            .labelsHidden()  // macOS shows a segmented picker's label beside it

            // Both pages stay alive side by side; switching slides between them and the card's
            // height follows.
            PageLayout(selection: mode == .text ? 0 : 1, reversed: !textFirst, level: level) {
                textComposer.page(active: mode == .text)
                fileComposer.page(active: mode == .files)
            }

            sendHint
                .font(.footnote)
                .foregroundStyle(.secondary)
        }
        .padding(Self.cardPadding)
        .background(Color.cardBackground, in: .rect(cornerRadius: Corner.composer))
        .clipShape(.rect(cornerRadius: Corner.composer))
        .onChange(of: mode) { if mode != .text { editorFocused = false; richEditorFocused = false } }
        .selectionFeedback(trigger: mode)
        .fileImporter(isPresented: $importing, allowedContentTypes: [.item], allowsMultipleSelection: true) { result in
            guard case .success(let urls) = result else { return }
            let (picked, folders) = OutgoingFile.files(at: urls)
            add(picked)
            if let notice = L10n.folders(folders, besideFiles: !picked.isEmpty) { notify(notice) }
        }
        .onChange(of: photoItems) { loadPhotos() }
    }

    private var textTab: some View { Text("Text", comment: "Composer mode: send text").tag(ComposeMode.text) }

    private var typing: AttributeContainer { selection.typingAttributes(in: text) }
    private var isBold: Bool { BeamOverTextFormatting.traits(of: typing[FontKey.self]).bold }
    private var isItalic: Bool { BeamOverTextFormatting.traits(of: typing[FontKey.self]).italic }
    private var isUnderlined: Bool { typing[UnderlineKey.self] != nil }
    private var isStruck: Bool { typing[StrikeKey.self] != nil }
    private var listKind: ListKind? { TextLists.kind(in: text, selection: selection) }

    private var textComposer: some View {
        VStack(spacing: 10) {
            #if os(iOS)
            if !formatsOnKeyboard {
                formatRow.transition(.opacity)
            }
            #else
            formatRow
            #endif

            editor
                // Second to an empty Files tab, it starts at that tab's height and grows with its text.
                .frame(minHeight: level && !textFirst ? nil : min(Self.editorHeight, editorLimit), maxHeight: min(340, editorLimit))
                .padding(Self.editorPadding)
                .background(Color.fieldBackground, in: .rect(cornerRadius: Corner.field))
                .overlay(alignment: .topLeading) {
                    if text.characters.isEmpty {
                        Text("Write or paste text …", comment: "Placeholder of the text editor")
                            .foregroundStyle(.tertiary)
                            // Where the editor puts its caret: the 10 pt around it,
                            // plus the line fragment padding (5 pt) and the text
                            // container inset (8 pt at the top on iOS, none on a
                            // Mac).
                            #if os(iOS)
                            .padding(.leading, 15).padding(.top, 18)
                            #else
                            .padding(.leading, 15).padding(.top, 10)
                            #endif
                            .allowsHitTesting(false)
                    }
                }
                .onChange(of: text) { old, new in continueList(old: old, new: new) }
        }
        #if os(iOS)
        .reportsKeyboardRoom($keyboardRoom, typing: (editorFocused || richEditorFocused) && keyboardUp, covered: covered)
        .padding(.bottom, barRoom + gapAboveKeyboard)
        .id(Self.editorPage)
        .onChange(of: keyboardRoom) { if keyboardRoom != nil { reveal() } }
        .onChange(of: barRoom) { if keyboardRoom != nil { reveal() } }
        .onChange(of: text) { if keyboardRoom != nil { reveal() } }
        .toolbar {
            if #available(iOS 26.0, *), formatsOnKeyboard {
                ToolbarItem(placement: .keyboard) { keyboardFormats }
            }
        }
        // Lying down, an iPhone has room for hardly more than a line between its title and the
        // keyboard.
        .toolbar(hidesTitle ? .hidden : .automatic, for: .navigationBar)
        #endif
    }

    @ViewBuilder
    private var editor: some View {
        if #available(iOS 26.0, macOS 26.0, *) {
            TextEditor(text: $text, selection: $selection.selection)
                .focused($editorFocused)
                .font(.body)
                .scrollContentBackground(.hidden)
                .attributedTextFormattingDefinition(BeamOverTextFormatting.Definition())
                // The system's "Aa" panel offers far more than BeamOver sends.
                .textInputFormattingControlVisibility(.hidden, for: .all)
        } else {
            #if os(iOS)
            RichTextView(text: $text, cursor: $selection, isFocused: $richEditorFocused,
                         keyboardBar: formatsOnKeyboard ? AnyView(keyboardFormats) : nil)
            #else
            RichTextView(text: $text, cursor: $selection, isFocused: $richEditorFocused)
            #endif
        }
    }

    /// Without files the tabs share the height of the first, unless the keyboard leaves too little room.
    private var level: Bool { files.isEmpty && editorLimit >= Self.editorHeight }

    private var editorLimit: CGFloat {
        #if os(iOS)
        if let keyboardRoom { return keyboardRoom.editorHeight(beside: formatsOnKeyboard ? barRoom : KeyboardRoom.row) - 2 * Self.editorPadding }
        #endif
        return .infinity
    }

    private var formatRow: some View {
        HStack(spacing: Self.rowSpacing) {
            // A scroll view clips a pressed button's glass, so it reaches out past the buttons, its
            // margins keeping them in place.
            ScrollView(.horizontal) {
                HStack(spacing: 6) { formatButtons }
            }
            .scrollIndicators(.hidden)
            .scrollBounceBehavior(.basedOnSize)
            .contentMargins(.vertical, PressedGlass.room, for: .scrollContent)
            .contentMargins(.leading, Self.cardPadding, for: .scrollContent)
            .contentMargins(.trailing, Self.rowSpacing, for: .scrollContent)
            // 6 pt above and below the buttons; the rest of the margins overlaps the spacing around
            // the row.
            .padding(.vertical, 6 - PressedGlass.room)
            .padding(.leading, -Self.cardPadding)
            .padding(.trailing, -Self.rowSpacing)
            pasteButton
            clearButton
        }
        .dynamicTypeSize(...DynamicTypeSize.xLarge)  // the symbols have a fixed place
    }

    #if os(iOS)
    /// One item: as an item each, the system would put those that don't fit its wide spacing into a menu.
    private var keyboardFormats: some View {
        HStack(spacing: 0) {
            ForEach(formats) { format in
                FormatButton(symbol: format.symbol, label: format.label, active: format.active, action: format.toggle, bare: true)
            }
            pasteButton.padding(.horizontal, 4)
            Button(action: clear) { Image(systemName: "xmark").bareBarButton() }
                .buttonStyle(.plain)
                .disabled(text.characters.isEmpty)
                .accessibilityLabel(clearLabel)
        }
        .dynamicTypeSize(...DynamicTypeSize.xLarge)  // all eight stay in the bar
        .onGeometryChange(for: CGFloat.self) { $0.frame(in: .global).minY.rounded() } action: { keyboardBarTop = $0 }
    }
    #endif

    @ViewBuilder
    private var pasteButton: some View {
        #if os(macOS)
        if #available(macOS 26.0, *) {
            systemPasteButton
        } else {
            // The system's is smaller than the buttons around it, and macOS doesn't ask before pasting.
            Button {
                if let pasted = PasteboardText.read(.general) { replaceText(with: pasted) }
            } label: {
                Image(systemName: "doc.on.clipboard").frame(width: 22, height: 22)
            }
            .glassCircleButton()
            .accessibilityLabel(Text("Paste"))
        }
        #else
        if #available(iOS 26.0, *) {
            systemPasteButton
        } else {
            RoundPasteButton(action: paste).fixedSize()
        }
        #endif
    }

    private func paste(_ providers: [NSItemProvider]) {
        Task { @MainActor in
            if let pasted = await RichTextBridge.load(from: providers) { replaceText(with: pasted) }
        }
    }

    private func replaceText(with pasted: AttributedString) {
        var pasted = pasted
        BeamOverTextFormatting.constrain(&pasted)
        withMotion { text = pasted }
        selection = TextCursor()
    }

    private var systemPasteButton: some View {
        PasteButton(supportedContentTypes: Self.pasteTypes, payloadAction: paste)
        .labelStyle(.iconOnly)
        .buttonBorderShape(.circle)
        .tint(Color.prominentFill)
    }

    static let pasteTypes: [UTType] = [.html, .flatRTFD, .rtf, .plainText]

    private var clearButton: some View {
        Button(action: clear) { Image(systemName: "xmark").frame(width: 22, height: 22) }
            .glassCircleButton()
            .disabled(text.characters.isEmpty)
            .accessibilityLabel(clearLabel)
    }

    private var clearLabel: Text { Text("Clear", comment: "Button: empties the text editor") }

    private func clear() {
        withMotion { text = AttributedString() }
        selection = TextCursor()
        Feedback.notify(.removed)
    }

    private func continueList(old: AttributedString, new: AttributedString) {
        // Next turn, so the editor's own selection update for this keystroke has landed.
        Task { @MainActor in
            // First, as every keystroke comes through here and the rest looks at the whole text.
            guard TextLists.isAfterLineBreak(text, selection), text == new else { return }
            var edited = text
            var cursor = selection
            if keepingStyle(&edited, &cursor, { TextLists.handleReturn(old: old, text: &$0, selection: &$1) }) {
                text = edited
                selection = cursor
            }
        }
    }

    /// A list's prefix has no formatting: put before the cursor, it would change the style of what is typed
    /// next.
    private func keepingStyle<Result>(_ text: inout AttributedString, _ selection: inout TextCursor,
                                      _ change: (inout AttributedString, inout TextCursor) -> Result) -> Result {
        let style = selection.typingAttributes(in: text)
        let result = change(&text, &selection)
        if selection.isEmpty(in: text) {
            selection.transformAttributes(in: &text) {
                $0[FontKey.self] = style[FontKey.self]
                $0[UnderlineKey.self] = style[UnderlineKey.self]
                $0[StrikeKey.self] = style[StrikeKey.self]
            }
        }
        return result
    }

    private var formatButtons: some View {
        ForEach(formats) { format in
            FormatButton(symbol: format.symbol, label: format.label, active: format.active, action: format.toggle)
        }
    }

    private var formats: [TextFormat] {
        let listKind = listKind
        return [
            TextFormat(symbol: "bold", label: String(localized: "Bold"), active: isBold) { selection.toggle(.bold, in: &text) },
            TextFormat(symbol: "italic", label: String(localized: "Italic"), active: isItalic) { selection.toggle(.italic, in: &text) },
            TextFormat(symbol: "underline", label: String(localized: "Underline"), active: isUnderlined) { selection.toggle(.underline, in: &text) },
            TextFormat(symbol: "strikethrough", label: String(localized: "Strikethrough"), active: isStruck) { selection.toggle(.strikethrough, in: &text) },
            TextFormat(symbol: "list.bullet", label: String(localized: "Bulleted List"), active: listKind == .bullet) {
                keepingStyle(&text, &selection) { TextLists.toggle(.bullet, text: &$0, selection: &$1) }
            },
            TextFormat(symbol: "list.number", label: String(localized: "Numbered List"), active: listKind == .numbered) {
                keepingStyle(&text, &selection) { TextLists.toggle(.numbered, text: &$0, selection: &$1) }
            },
        ]
    }

    private var fileComposer: some View {
        VStack(spacing: 12) {
            if files.isEmpty {
                Text("No files chosen yet.")
                    .fixedSize(horizontal: false, vertical: true)
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                    .frame(maxWidth: .infinity, minHeight: Self.emptyFiles, maxHeight: .infinity)
                    .transition(.unfolding(.opacity))
            } else {
                VStack(spacing: 0) {
                    ForEach(files) { file in
                        HStack(spacing: 12) {
                            Image(systemName: symbol(for: file.mime))
                                .font(.title3).foregroundStyle(.tint)
                                .frame(width: 30)
                            VStack(alignment: .leading, spacing: 2) {
                                Text(file.name).lineLimit(1).truncationMode(.middle)
                                if let problem = file.problem {
                                    Text(problem).font(.caption).foregroundStyle(.red)
                                } else if !file.isLoading {
                                    Text(L10n.bytes(file.size)).font(.caption).foregroundStyle(.secondary)
                                }
                            }
                            Spacer(minLength: 0)
                            if file.isLoading { ProgressView().controlSize(.small) }
                            Button {
                                withMotion { files.removeAll { $0.id == file.id } }
                                Feedback.notify(.removed)
                            } label: {
                                Image(systemName: "xmark.circle.fill").foregroundStyle(.secondary)
                                    #if os(iOS)
                                    // A finger-sized target; the row keeps
                                    // its height.
                                    .contentShape(.rect.inset(by: -12))
                                    #endif
                            }
                            .buttonStyle(.plain)
                            .accessibilityLabel(Text("Remove \(file.name)", comment: "VoiceOver: removes a file from the selection; %@ is its name"))
                        }
                        .padding(.vertical, 8)
                        .transition(.unfolding())
                    }
                    HStack {
                        Text("Total: \(L10n.bytes(files.reduce(0) { $0 + $1.size }))", comment: "Total size of the chosen files")
                        Spacer()
                        if files.contains(where: \.isLoading) { Text("Loading photos …") }
                    }
                    .font(.caption).foregroundStyle(.secondary)
                    .contentTransition(.numericText())
                    .padding(.top, 4)
                }
                .transition(.unfolding(.opacity))
            }
            HStack(spacing: 10) {
                PhotosPicker(selection: $photoItems, matching: .any(of: [.images, .videos]), photoLibrary: .shared()) {
                    Label("Photos", systemImage: "photo.on.rectangle").frame(maxWidth: .infinity)
                }
                Button { importing = true } label: {
                    Label("Files", systemImage: "folder").frame(maxWidth: .infinity)
                }
            }
            .lineLimit(1)
            .minimumScaleFactor(0.5)
            .glassButton()
            .controlSize(.large)
            .fixedSize(horizontal: false, vertical: true)
        }
    }

    private func add(_ new: [OutgoingFile]) {
        withMotion { files.append(contentsOf: new.filter { n in !files.contains { $0.url == n.url } }) }
    }

    /// The photos can be sent at once: each loads on its own (from iCloud if it has to), and a send waits
    /// for those it needs.
    private func loadPhotos() {
        let items = photoItems
        guard !items.isEmpty else { return }
        photoItems = []
        let files = $files
        add(items.map { item in
            let type = item.supportedContentTypes.first
            let video = type?.conforms(to: .audiovisualContent) == true
            let name = video ? String(localized: "Video", comment: "Name of a picked video while it is still loading")
                : String(localized: "Photo", comment: "Name of a picked photo while it is still loading")
            return OutgoingFile.loading(name, mime: type?.preferredMIMEType ?? (video ? "video/mp4" : "image/jpeg")) {
                try await PhotoLoads.shared.enter()
                defer { Task { await PhotoLoads.shared.leave() } }
                guard let media = try await item.loadTransferable(type: PickedMedia.self),
                      let file = OutgoingFile(url: media.url, lease: media.lease) else { throw CocoaError(.fileReadUnknown) }
                return file
            } finished: { file in
                guard let index = files.wrappedValue.firstIndex(where: { $0.id == file.id }) else { return }  // removed meanwhile
                withAnimation { files.wrappedValue[index] = file }
            }
        })
    }
}
