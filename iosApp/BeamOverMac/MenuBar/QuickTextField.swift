import AppKit
import SwiftUI

/// Grows up to four lines, then scrolls. SwiftUI's vertical `TextField` doesn't scroll beyond its
/// `lineLimit`, so what is pasted or typed after that stays out of reach.
struct QuickTextField: View {
    let placeholder: String
    @Binding var text: String

    var body: some View { Field(placeholder: placeholder, value: text, text: $text) }
}

private struct Field: NSViewRepresentable {
    let placeholder: String
    /// SwiftUI asks for the height again only where a value changed; a binding stays the same.
    let value: String
    let text: Binding<String>

    func makeNSView(context: Context) -> QuickTextBox {
        let box = QuickTextBox(placeholder: placeholder)
        box.textView.delegate = context.coordinator
        return box
    }

    func updateNSView(_ box: QuickTextBox, context: Context) {
        context.coordinator.text = text
        guard box.textView.string != value else { return }
        box.textView.string = value
        box.textView.needsDisplay = true
        // Its steps belong to the text that was replaced.
        box.undo.removeAllActions()
    }

    func sizeThatFits(_ proposal: ProposedViewSize, nsView box: QuickTextBox, context: Context) -> CGSize? {
        guard let width = proposal.width, width.isFinite else { return nil }
        return CGSize(width: width, height: box.height(width: width))
    }

    func makeCoordinator() -> Coordinator { Coordinator(text: text) }

    @MainActor
    final class Coordinator: NSObject, NSTextViewDelegate {
        var text: Binding<String>

        init(text: Binding<String>) { self.text = text }

        func textDidChange(_ notification: Notification) {
            guard let view = notification.object as? NSTextView else { return }
            text.wrappedValue = view.string
            view.scrollRangeToVisible(view.selectedRange())
        }

        func undoManager(for view: NSTextView) -> UndoManager? { (view as? QuickTextView)?.box?.undo }

        /// As a text field: Return selects all, Option-Return breaks the line, Tab leaves.
        func textView(_ view: NSTextView, doCommandBy command: Selector) -> Bool {
            switch command {
            case #selector(NSResponder.insertNewline(_:)): view.selectAll(nil)
            case #selector(NSResponder.insertTab(_:)): view.window?.selectNextKeyView(nil)
            case #selector(NSResponder.insertBacktab(_:)): view.window?.selectPreviousKeyView(nil)
            default: return false
            }
            return true
        }
    }
}

/// The frame of a real text field with a scrolling text view in it.
final class QuickTextBox: NSView {
    private static let lines: CGFloat = 4
    private static let inset: CGFloat = 4
    private static let font = NSFont.systemFont(ofSize: NSFont.systemFontSize)

    let textView: QuickTextView
    let undo = UndoManager()
    private let scrollView = NSScrollView()
    private let bezel = NSTextField()
    private let ring = FocusRing()
    /// Lays the text out on its own, so SwiftUI may ask for any width without moving what is on screen.
    private let measure = NSLayoutManager()
    private let measured = NSTextContainer()
    private var observers: [NSObjectProtocol] = []

    init(placeholder: String) {
        textView = QuickTextView(usingTextLayoutManager: false)
        super.init(frame: .zero)
        textView.box = self
        textView.placeholder = placeholder
        textView.font = Self.font
        textView.textColor = .controlTextColor
        textView.drawsBackground = false
        textView.isRichText = false
        textView.importsGraphics = false
        textView.allowsUndo = true
        textView.isContinuousSpellCheckingEnabled = true
        textView.isAutomaticSpellingCorrectionEnabled = NSSpellChecker.isAutomaticSpellingCorrectionEnabled
        textView.isAutomaticTextReplacementEnabled = NSSpellChecker.isAutomaticTextReplacementEnabled
        // Links and code must arrive as they were typed.
        textView.isAutomaticQuoteSubstitutionEnabled = false
        textView.isAutomaticDashSubstitutionEnabled = false
        textView.textContainerInset = .zero
        textView.textContainer?.lineFragmentPadding = 2
        textView.textContainer?.widthTracksTextView = true
        textView.isVerticallyResizable = true
        textView.isHorizontallyResizable = false
        textView.autoresizingMask = .width
        textView.maxSize = NSSize(width: CGFloat.greatestFiniteMagnitude, height: .greatestFiniteMagnitude)

        measured.lineFragmentPadding = 2
        measured.maximumNumberOfLines = Int(Self.lines)
        measure.addTextContainer(measured)
        textView.textStorage?.addLayoutManager(measure)

        bezel.isEditable = false
        bezel.isSelectable = false
        bezel.isBezeled = true
        bezel.bezelStyle = .roundedBezel
        bezel.drawsBackground = true
        bezel.refusesFirstResponder = true
        bezel.setAccessibilityElement(false)

        scrollView.drawsBackground = false
        scrollView.borderType = .noBorder
        scrollView.hasVerticalScroller = true
        scrollView.autohidesScrollers = true
        // A scroller that takes room would wrap the text at another width than measured.
        scrollView.scrollerStyle = .overlay
        scrollView.verticalScrollElasticity = .none
        scrollView.automaticallyAdjustsContentInsets = false
        scrollView.documentView = textView
        scrollView.setAccessibilityElement(false)

        ring.isHidden = true
        subviews = [bezel, scrollView, ring]
    }

    required init?(coder: NSCoder) { nil }

    func height(width: CGFloat) -> CGFloat {
        let line = measure.defaultLineHeight(for: Self.font)
        measured.size = NSSize(width: max(1, width - 2 * Self.inset), height: .greatestFiniteMagnitude)
        measure.ensureLayout(for: measured)
        let used = measure.usedRect(for: measured).height
        return min(max(used, line), Self.lines * line).rounded(.up) + 2 * Self.inset
    }

    override func layout() {
        super.layout()
        bezel.frame = bounds
        ring.frame = bounds.insetBy(dx: -FocusRing.width, dy: -FocusRing.width)
        let old = scrollView.frame
        scrollView.frame = bounds.insetBy(dx: Self.inset, dy: Self.inset)
        // While it grows, the text would otherwise stay where the lower field had scrolled to.
        if scrollView.frame.size != old.size {
            textView.scrollRangeToVisible(textView.isFocused ? textView.selectedRange() : NSRange(location: 0, length: 0))
        }
    }

    /// The edge around the text belongs to the field, too.
    override func mouseDown(with event: NSEvent) { window?.makeFirstResponder(textView) }

    override func hitTest(_ point: NSPoint) -> NSView? {
        guard let view = super.hitTest(point) else { return nil }
        return view.isDescendant(of: scrollView) ? view : self
    }

    override func viewDidMoveToWindow() {
        super.viewDidMoveToWindow()
        observers.forEach(NotificationCenter.default.removeObserver)
        guard let window else { return observers = [] }
        observers = [NSWindow.didBecomeKeyNotification, NSWindow.didResignKeyNotification].map { name in
            NotificationCenter.default.addObserver(forName: name, object: window, queue: .main) { [weak self] _ in
                MainActor.assumeIsolated { self?.focusChanged() }
            }
        }
    }

    func focusChanged() {
        ring.isHidden = !(textView.isFocused && window?.isKeyWindow == true)
    }
}

final class QuickTextView: NSTextView {
    weak var box: QuickTextBox?
    var placeholder = ""
    private(set) var isFocused = false

    override func becomeFirstResponder() -> Bool {
        guard super.becomeFirstResponder() else { return false }
        isFocused = true
        box?.focusChanged()
        // Reached with Tab, not with a click.
        if NSApp.currentEvent?.type == .keyDown { selectAll(nil) }
        return true
    }

    override func resignFirstResponder() -> Bool {
        guard super.resignFirstResponder() else { return false }
        isFocused = false
        box?.focusChanged()
        setSelectedRange(NSRange(location: selectedRange().upperBound, length: 0))
        return true
    }

    /// Whatever is dropped goes to the drop zone around the field.
    override var acceptableDragTypes: [NSPasteboard.PasteboardType] { [] }

    override func draw(_ dirtyRect: NSRect) {
        super.draw(dirtyRect)
        guard string.isEmpty else { return }
        placeholder.draw(at: NSPoint(x: textContainer?.lineFragmentPadding ?? 0, y: 0),
                         withAttributes: [.font: font as Any, .foregroundColor: Self.placeholderColor])
    }

    /// The system's own is black on the dark material the window has before macOS 26.
    private static var placeholderColor: NSColor {
        if #available(macOS 26.0, *) { .placeholderTextColor } else { .labelColor.withAlphaComponent(0.35) }
    }

    override func didChangeText() {
        super.didChangeText()
        // Only the changed glyphs are redrawn otherwise, not the placeholder.
        needsDisplay = true
    }

    override func accessibilityRole() -> NSAccessibility.Role? { .textField }
    override func accessibilityPlaceholderValue() -> String? { placeholder }
}

/// The text view can't have the system's ring: the scroll view clips it.
private final class FocusRing: NSView {
    static let width: CGFloat = 3

    override func hitTest(_ point: NSPoint) -> NSView? { nil }

    override func draw(_ dirtyRect: NSRect) {
        let path = NSBezierPath(roundedRect: bounds.insetBy(dx: Self.width / 2, dy: Self.width / 2), xRadius: 7.5, yRadius: 7.5)
        path.lineWidth = Self.width
        NSColor.keyboardFocusIndicatorColor.setStroke()
        path.stroke()
    }
}
