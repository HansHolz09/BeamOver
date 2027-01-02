import SwiftUI

private typealias FontKey = AttributeScopes.SwiftUIAttributes.FontAttribute
private typealias UnderlineKey = AttributeScopes.SwiftUIAttributes.UnderlineStyleAttribute
private typealias StrikeKey = AttributeScopes.SwiftUIAttributes.StrikethroughStyleAttribute
private typealias LinkKey = AttributeScopes.FoundationAttributes.LinkAttribute

/// The composer's editor before iOS 26 and macOS 26, where SwiftUI's own only takes plain text. Shows nothing
/// but what BeamOver sends: bold, italic, underlined, struck through and links.
@MainActor
struct RichTextView {
    @Binding var text: AttributedString
    @Binding var cursor: TextCursor
    @Binding var isFocused: Bool
    #if os(iOS)
    /// SwiftUI puts its own bar only on the keyboard of its own text views.
    var keyboardBar: AnyView?
    #endif
    /// Made anew when the text size changes.
    @Environment(\.dynamicTypeSize) private var textSize

    func makeCoordinator() -> Coordinator { Coordinator(self) }

    func toggle(_ style: TextStyle) {
        var (text, cursor) = (text, cursor)
        cursor.toggle(style, in: &text)
        self.text = text
        self.cursor = cursor
    }

    @MainActor
    final class Coordinator: NSObject {
        var parent: RichTextView
        /// What the view shows, as BeamOver keeps it.
        private var shown = AttributedString()
        private var shownSize: DynamicTypeSize?
        /// While BeamOver changes the view itself, which reports that like typing.
        private var isUpdating = false
        /// Chosen while a character was half-composed, for what is typed after it.
        private var pending: AttributeContainer?
        private var wasFocused = false

        init(_ parent: RichTextView) { self.parent = parent }

        fileprivate func update(_ view: any RichTextHost) {
            // A half-composed character (Japanese, accents) would be lost.
            guard !view.isComposing || parent.text != shown else {
                let typing = parent.cursor.typingAttributes(in: shown)
                if typing != style(of: view) { pending = typing }
                return
            }
            isUpdating = true
            defer { isUpdating = false }
            if parent.text != shown || parent.textSize != shownSize {
                if parent.textSize == shownSize, parent.text.characters.elementsEqual(shown.characters) {
                    shown = parent.text
                    view.restyle(RichTextAttributes.native(shown))
                } else {
                    show(parent.text, in: view)
                }
                shownSize = parent.textSize
            }
            let offsets = parent.cursor.offsets(in: shown)
            let range = view.contents.string.utf16Range(ofCharacters: offsets)
            if view.selected != range { view.selected = range }
            let typing = typing(parent.cursor.typingAttributes(in: shown), in: view)
            if !(view.typing as NSDictionary).isEqual(to: typing) { view.typing = typing }
        }

        private func show(_ text: AttributedString, in view: any RichTextHost) {
            shown = text
            let new = RichTextAttributes.native(text)
            let old = view.contents.string as NSString, string = new.string as NSString
            if old as String != new.string {
                var start = 0, oldEnd = old.length, end = string.length
                while start < min(oldEnd, end), old.character(at: start) == string.character(at: start) { start += 1 }
                while oldEnd > start, end > start, old.character(at: oldEnd - 1) == string.character(at: end - 1) { oldEnd -= 1; end -= 1 }
                // Never through the middle of an emoji.
                let range = old.rangeOfComposedCharacterSequences(for: NSRange(location: start, length: oldEnd - start))
                let inserted = NSRange(location: range.location, length: string.length - (old.length - range.length))
                view.replace(range, with: string.substring(with: inserted))
            }
            view.contents.style(like: new)
        }

        fileprivate func changed(_ view: any RichTextHost) {
            guard !isUpdating else { return }
            let text = RichTextAttributes.attributed(view.contents)
            settle(view)
            // Colors, sizes or pictures, from another app or the system's menus.
            if !view.isComposing, RichTextAttributes.hasForeign(view.contents) {
                let selected = view.selected, before = view.contents.length
                isUpdating = true
                show(text, in: view)
                let removed = before - view.contents.length
                view.selected = removed == 0 ? selected : NSRange(location: min(max(0, selected.location - removed), view.contents.length), length: 0)
                isUpdating = false
            }
            if !view.isComposing, RichTextAttributes.isForeign(view.typing) { view.typing = typing(style(of: view), in: view) }
            shown = text
            shownSize = parent.textSize
            parent.cursor = cursor(of: view)
            parent.text = text
        }

        fileprivate func moved(_ view: any RichTextHost) {
            // In the middle of an edit the text is not up to date yet; `changed` follows.
            guard !isUpdating, view.contents.length == shown.utf16Count else { return }
            settle(view)
            if view.selected.length == 0, view.typing[.link] != nil, link(around: view) == nil { view.typing = typing(style(of: view), in: view) }
            parent.cursor = cursor(of: view)
        }

        private func settle(_ view: any RichTextHost) {
            guard let style = pending, !view.isComposing else { return }
            pending = nil
            view.typing = typing(style, in: view)
        }

        private func cursor(of view: any RichTextHost) -> TextCursor {
            TextCursor(view.contents.string.characterRange(ofUTF16: view.selected), style: pending ?? style(of: view))
        }

        private func style(of view: any RichTextHost) -> AttributeContainer {
            var style = RichTextAttributes.container(view.typing)
            style[LinkKey.self] = nil
            return style
        }

        private func typing(_ style: AttributeContainer, in view: any RichTextHost) -> [NSAttributedString.Key: Any] {
            var typing = RichTextAttributes.native(style, links: false)
            typing[.link] = link(around: view)
            return typing
        }

        /// Only from within: what follows a link doesn't belong to it.
        private func link(around view: any RichTextHost) -> Any? {
            let place = view.selected
            guard place.length == 0, place.location > 0, place.location < view.contents.length,
                  let before = view.contents.attribute(.link, at: place.location - 1, effectiveRange: nil) as? NSObject,
                  let after = view.contents.attribute(.link, at: place.location, effectiveRange: nil) as? NSObject, before == after else { return nil }
            return before
        }

        /// Only when BeamOver takes the focus away: as the view gets it, an update may still come with the old
        /// value, and the keyboard would close again.
        fileprivate func losesFocus() -> Bool {
            defer { wasFocused = parent.isFocused }
            return wasFocused && !parent.isFocused
        }

        fileprivate func focus(_ focused: Bool) { if parent.isFocused != focused { parent.isFocused = focused } }
    }
}

/// What `UITextView` and `NSTextView` have in common.
@MainActor
fileprivate protocol RichTextHost: AnyObject {
    var contents: NSTextStorage { get }
    var selected: NSRange { get set }
    var typing: [NSAttributedString.Key: Any] { get set }
    var isComposing: Bool { get }
    /// As if typed, so that it can be undone.
    func replace(_ range: NSRange, with string: String)
    /// Changes only the formatting, so that it can be undone.
    func restyle(_ text: NSAttributedString)
}

private extension RichTextHost {
    /// After Undo, which leaves the style for typing as it was.
    func typeLikeText() {
        guard contents.length > 0 else { return }
        typing = contents.attributes(at: selected.length > 0 ? selected.location : max(0, selected.location - 1), effectiveRange: nil)
    }
}

private extension NSTextStorage {
    /// With the formatting of `text`, which has the same letters.
    func style(like text: NSAttributedString) {
        beginEditing()
        text.enumerateAttributes(in: NSRange(location: 0, length: text.length)) { attributes, range, _ in setAttributes(attributes, range: range) }
        endEditing()
    }
}

@MainActor
private enum RichTextAttributes {
    static func native(_ container: AttributeContainer, links: Bool = true) -> [NSAttributedString.Key: Any] {
        let (bold, italic) = BeamOverTextFormatting.traits(of: container[FontKey.self])
        #if os(iOS)
        let color = PlatformColor.label
        #else
        let color = PlatformColor.textColor
        #endif
        var result: [NSAttributedString.Key: Any] = [.font: PlatformFont.body.adding(bold: bold, italic: italic), .foregroundColor: color]
        if container[UnderlineKey.self] != nil { result[.underlineStyle] = NSUnderlineStyle.single.rawValue }
        if container[StrikeKey.self] != nil { result[.strikethroughStyle] = NSUnderlineStyle.single.rawValue }
        if links, let link = container[LinkKey.self] { result[.link] = link }
        return result
    }

    static func native(_ text: AttributedString) -> NSAttributedString {
        let result = NSMutableAttributedString()
        for run in text.runs { result.append(NSAttributedString(string: String(text[run.range].characters), attributes: native(run.attributes))) }
        return result
    }

    static func container(_ attributes: [NSAttributedString.Key: Any]) -> AttributeContainer {
        var result = AttributeContainer()
        if let font = attributes[.font] as? PlatformFont { result[FontKey.self] = RichTextBridge.font(bold: font.isBold, italic: font.isItalic) }
        if let underline = attributes[.underlineStyle] as? Int, underline != 0 { result[UnderlineKey.self] = .single }
        if let strike = attributes[.strikethroughStyle] as? Int, strike != 0 { result[StrikeKey.self] = .single }
        if let url = attributes[.link] as? URL ?? (attributes[.link] as? String).flatMap(URL.init(string:)) { result[LinkKey.self] = url }
        return result
    }

    static func hasForeign(_ contents: NSAttributedString) -> Bool {
        var found = contents.string.contains("\u{FFFC}")
        contents.enumerateAttributes(in: NSRange(location: 0, length: contents.length)) { attributes, _, stop in
            if isForeign(attributes) { found = true }
            stop.pointee = ObjCBool(found)
        }
        return found
    }

    static func isForeign(_ attributes: [NSAttributedString.Key: Any]) -> Bool {
        let own = native(AttributeContainer())
        if let color = attributes[.foregroundColor] as? PlatformColor, color != own[.foregroundColor] as? PlatformColor { return true }
        // Another family is the system's own choice, for emoji and other scripts.
        if let font = attributes[.font] as? PlatformFont, font.pointSize != PlatformFont.body.pointSize { return true }
        let others: [NSAttributedString.Key] = [.backgroundColor, .attachment, .shadow, .strokeWidth, .strokeColor, .kern, .baselineOffset, .obliqueness, .expansion, .ligature]
        if others.contains(where: { attributes[$0] != nil }) { return true }
        #if os(macOS)
        if attributes[.superscript] != nil { return true }
        #endif
        if #available(iOS 18.0, macOS 15.0, *), attributes[.textHighlightStyle] != nil { return true }
        guard let paragraph = attributes[.paragraphStyle] as? NSParagraphStyle else { return false }
        return paragraph.alignment != .natural && paragraph.alignment != .left || paragraph.headIndent != 0 || paragraph.firstLineHeadIndent != 0 || !paragraph.textLists.isEmpty
    }

    static func attributed(_ contents: NSAttributedString) -> AttributedString {
        var result = AttributedString()
        contents.enumerateAttributes(in: NSRange(location: 0, length: contents.length)) { attributes, range, _ in
            // Pictures have no text.
            let string = (contents.string as NSString).substring(with: range).replacingOccurrences(of: "\u{FFFC}", with: "")
            result.append(AttributedString(string, attributes: container(attributes)))
        }
        return result
    }
}

private extension AttributedString {
    var utf16Count: Int { String(characters).utf16.count }
}

private extension String {
    func utf16Range(ofCharacters offsets: Range<Int>) -> NSRange {
        let lower = index(startIndex, offsetBy: offsets.lowerBound, limitedBy: endIndex) ?? endIndex
        let upper = index(lower, offsetBy: offsets.count, limitedBy: endIndex) ?? endIndex
        return NSRange(lower..<upper, in: self)
    }

    func characterRange(ofUTF16 range: NSRange) -> Range<Int> {
        let lower = self[..<Index(utf16Offset: min(range.lowerBound, utf16.count), in: self)].count
        return lower..<max(lower, self[..<Index(utf16Offset: min(range.upperBound, utf16.count), in: self)].count)
    }
}

#if os(iOS)
extension RichTextView: UIViewRepresentable {
    func makeUIView(context: Context) -> RichUITextView {
        let view = RichUITextView()
        view.backgroundColor = .clear
        view.allowsEditingTextAttributes = true
        if #available(iOS 18.0, *) {
            // Else a panel with fonts, sizes and colors, and emoji that are pictures.
            view.textFormattingConfiguration = nil
            view.supportsAdaptiveImageGlyph = false
        }
        view.alwaysBounceVertical = false
        view.delegate = context.coordinator
        // Else the longest line would decide how wide the card is.
        view.setContentCompressionResistancePriority(.defaultLow, for: .horizontal)
        return view
    }

    func updateUIView(_ view: RichUITextView, context: Context) {
        context.coordinator.parent = self
        context.coordinator.update(view)
        view.showBar(keyboardBar)
        if context.coordinator.losesFocus(), view.isFirstResponder { view.resignFirstResponder() }
    }

    /// Any height it is offered, or that of its text.
    func sizeThatFits(_ proposal: ProposedViewSize, uiView: RichUITextView, context: Context) -> CGSize? {
        guard let width = proposal.width, width.isFinite else { return nil }
        let height = proposal.height.flatMap { $0.isFinite ? $0 : nil }
        return CGSize(width: width, height: height ?? uiView.sizeThatFits(CGSize(width: width, height: .greatestFiniteMagnitude)).height)
    }
}

final class RichUITextView: UITextView, RichTextHost {
    fileprivate var contents: NSTextStorage { textStorage }
    fileprivate var selected: NSRange { get { selectedRange } set { selectedRange = newValue } }
    fileprivate var typing: [NSAttributedString.Key: Any] { get { typingAttributes } set { typingAttributes = newValue } }
    fileprivate var isComposing: Bool { markedTextRange != nil }

    fileprivate func replace(_ range: NSRange, with string: String) {
        guard let start = position(from: beginningOfDocument, offset: range.location), let end = position(from: start, offset: range.length),
              let place = textRange(from: start, to: end) else { return }
        replace(place, withText: string)
    }

    fileprivate func restyle(_ text: NSAttributedString) {
        let before = NSAttributedString(attributedString: textStorage)
        undoManager?.registerUndo(withTarget: self) { view in
            guard view.textStorage.string == before.string else { return }
            view.restyle(before)
            // For the buttons beside the keyboard.
            view.inputDelegate?.selectionWillChange(view)
            view.typeLikeText()
            view.inputDelegate?.selectionDidChange(view)
            view.delegate?.textViewDidChange?(view)
        }
        textStorage.style(like: text)
    }

    private var bar: UIHostingController<AnyView>?

    fileprivate func showBar(_ content: AnyView?) {
        guard let content else {
            guard bar != nil else { return }
            bar = nil
            inputAccessoryView = nil
            return reloadInputViews()
        }
        if let bar { return bar.rootView = content }
        let host = UIHostingController(rootView: content)
        host.view.backgroundColor = .clear
        host.safeAreaRegions = []
        let back = UIInputView(frame: CGRect(x: 0, y: 0, width: 0, height: 44), inputViewStyle: .keyboard)
        host.view.frame = back.bounds
        host.view.autoresizingMask = [.flexibleWidth, .flexibleHeight]
        back.addSubview(host.view)
        bar = host
        inputAccessoryView = back
        reloadInputViews()
    }

    /// Like the paste button: UIKit would take HTML with a web view, colors and sizes included.
    override func paste(_ sender: Any?) {
        let providers = UIPasteboard.general.itemProviders
        Task {
            // A line break or a space alone is nothing to the bridge.
            guard var pasted = await RichTextBridge.load(from: providers) ?? UIPasteboard.general.string.map({ AttributedString($0) }) else { return }
            BeamOverTextFormatting.constrain(&pasted)
            let text = RichTextAttributes.native(pasted)
            let place = selectedRange
            replace(place, with: text.string)
            textStorage.replaceCharacters(in: NSRange(location: place.location, length: text.length), with: text)
            selectedRange = NSRange(location: place.location + text.length, length: 0)
            delegate?.textViewDidChange?(self)
            scrollRangeToVisible(selectedRange)
        }
    }
}

extension RichTextView.Coordinator: UITextViewDelegate {
    func textViewDidChange(_ textView: UITextView) { (textView as? RichUITextView).map(changed) }
    func textViewDidChangeSelection(_ textView: UITextView) { (textView as? RichUITextView).map(moved) }
    func textViewDidBeginEditing(_ textView: UITextView) { focus(true) }
    func textViewDidEndEditing(_ textView: UITextView) { focus(false) }
}
#else
extension RichTextView: NSViewRepresentable {
    func makeNSView(context: Context) -> NSScrollView {
        let scroll = RichNSTextView.scrollableTextView()
        scroll.drawsBackground = false
        scroll.hasVerticalScroller = true
        scroll.autohidesScrollers = true
        guard let view = scroll.documentView as? RichNSTextView else { return scroll }
        view.drawsBackground = false
        view.isRichText = true
        view.importsGraphics = false
        view.usesFontPanel = false
        view.usesRuler = false
        view.allowsUndo = true
        view.delegate = context.coordinator
        return scroll
    }

    func updateNSView(_ scroll: NSScrollView, context: Context) {
        guard let view = scroll.documentView as? RichNSTextView else { return }
        context.coordinator.parent = self
        context.coordinator.update(view)
        if context.coordinator.losesFocus(), let window = view.window, window.firstResponder === view { window.makeFirstResponder(nil) }
    }

    /// Any height it is offered, or that of its text.
    func sizeThatFits(_ proposal: ProposedViewSize, nsView: NSScrollView, context: Context) -> CGSize? {
        guard let width = proposal.width, width.isFinite, let view = nsView.documentView as? RichNSTextView else { return nil }
        if let height = proposal.height, height.isFinite { return CGSize(width: width, height: height) }
        let padding = 2 * (view.textContainer?.lineFragmentPadding ?? 0)
        let bounds = view.contents.boundingRect(with: CGSize(width: width - padding, height: .greatestFiniteMagnitude), options: [.usesLineFragmentOrigin, .usesFontLeading])
        return CGSize(width: width, height: bounds.height.rounded(.up))
    }
}

final class RichNSTextView: NSTextView, RichTextHost {
    fileprivate var contents: NSTextStorage { textStorage ?? NSTextStorage() }
    fileprivate var selected: NSRange { get { selectedRange() } set { setSelectedRange(newValue) } }
    fileprivate var typing: [NSAttributedString.Key: Any] { get { typingAttributes } set { typingAttributes = newValue } }
    fileprivate var isComposing: Bool { hasMarkedText() }

    fileprivate func replace(_ range: NSRange, with string: String) {
        guard shouldChangeText(in: range, replacementString: string) else { return }
        textStorage?.replaceCharacters(in: range, with: string)
        didChangeText()
    }

    fileprivate func restyle(_ text: NSAttributedString) {
        guard shouldChangeText(in: NSRange(location: 0, length: contents.length), replacementString: nil) else { return }
        contents.style(like: text)
        didChangeText()
    }

    /// AppKit doesn't report Undo and Redo as a change of the text.
    override func viewDidMoveToWindow() {
        super.viewDidMoveToWindow()
        for name in [Notification.Name.NSUndoManagerDidUndoChange, .NSUndoManagerDidRedoChange] {
            NotificationCenter.default.removeObserver(self, name: name, object: nil)
            if window != nil { NotificationCenter.default.addObserver(self, selector: #selector(undone), name: name, object: nil) }
        }
    }

    @objc private func undone(_ notification: Notification) {
        guard notification.object as? UndoManager === undoManager else { return }
        typeLikeText()
        (delegate as? RichTextView.Coordinator)?.changed(self)
    }

    /// Whatever is dropped goes to the drop zone around the editor.
    override var acceptableDragTypes: [NSPasteboard.PasteboardType] { [] }

    /// AppKit only reports the finished character, and the placeholder would lie over the others.
    override func setMarkedText(_ string: Any, selectedRange: NSRange, replacementRange: NSRange) {
        super.setMarkedText(string, selectedRange: selectedRange, replacementRange: replacementRange)
        (delegate as? RichTextView.Coordinator)?.changed(self)
    }

    override func unmarkText() {
        super.unmarkText()
        (delegate as? RichTextView.Coordinator)?.changed(self)
    }

    /// Without the formatting that BeamOver doesn't send.
    override func menu(for event: NSEvent) -> NSMenu? {
        let menu = super.menu(for: event)
        let own = [#selector(NSFontManager.addFontTrait(_:)), #selector(NSText.underline(_:))]
        for item in menu?.items ?? [] {
            guard let submenu = item.submenu else { continue }
            if submenu.items.contains(where: { $0.action.map(own.contains) ?? false }) {
                submenu.items.removeAll { !($0.action.map(own.contains) ?? false) }
            } else if submenu.items.contains(where: { $0.action == #selector(NSTextView.changeLayoutOrientation(_:)) }) {
                menu?.removeItem(item)
            }
        }
        return menu
    }

    override func becomeFirstResponder() -> Bool {
        let became = super.becomeFirstResponder()
        if became { (delegate as? RichTextView.Coordinator)?.focus(true) }
        return became
    }

    override func resignFirstResponder() -> Bool {
        let resigned = super.resignFirstResponder()
        if resigned { (delegate as? RichTextView.Coordinator)?.focus(false) }
        return resigned
    }

    override func paste(_ sender: Any?) {
        // A line break or a space alone is nothing to the bridge.
        guard var pasted = PasteboardText.read(.general) ?? NSPasteboard.general.string(forType: .string).map({ AttributedString($0) }) else { return }
        BeamOverTextFormatting.constrain(&pasted)
        let text = RichTextAttributes.native(pasted), place = selectedRange()
        guard shouldChangeText(in: place, replacementString: text.string) else { return }
        textStorage?.replaceCharacters(in: place, with: text)
        didChangeText()
        setSelectedRange(NSRange(location: place.location + text.length, length: 0))
        scrollRangeToVisible(selectedRange())
    }

    /// No Format menu offers them.
    override func performKeyEquivalent(with event: NSEvent) -> Bool {
        guard window?.firstResponder === self, event.modifierFlags.intersection(.deviceIndependentFlagsMask) == .command,
              let coordinator = delegate as? RichTextView.Coordinator else { return super.performKeyEquivalent(with: event) }
        switch event.charactersIgnoringModifiers {
        case "b": coordinator.parent.toggle(.bold)
        case "i": coordinator.parent.toggle(.italic)
        case "u": coordinator.parent.toggle(.underline)
        default: return super.performKeyEquivalent(with: event)
        }
        return true
    }
}

extension RichTextView.Coordinator: NSTextViewDelegate {
    func textDidChange(_ notification: Notification) { (notification.object as? RichNSTextView).map(changed) }
    func textViewDidChangeSelection(_ notification: Notification) { (notification.object as? RichNSTextView).map(moved) }
}
#endif
