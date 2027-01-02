import AppKit
import SwiftUI

/// Never takes the focus from the app the user works in (non-activating), and follows across Spaces.
@MainActor
final class IncomingPanel: IncomingListener {
    private let state = IncomingPanelState()
    private var panel: NSPanel?
    private var settling: (height: CGFloat, task: Task<Void, Never>)?
    var answer: (String, IncomingAnswer) -> Void = { _, _ in }
    var notificationsShown = false

    func offerArrived(_ offer: PendingOffer) {
        state.offers.append(offer)
    }

    func offerEnded(_ id: String) {
        state.offers.removeAll { $0.id == id }
    }

    func entriesRemoved(_ ids: Set<String>) {}

    func textArrived(_ item: ReceivedItem) {
        state.text = item
    }

    func filesArrived(_ item: ReceivedItem) {}

    func noRoom(_ transfer: IncomingTransfer) {}

    func windowsChanged(inFront: Bool) { update(windowInFront: inFront) }

    func update(windowInFront: Bool) {
        if windowInFront || notificationsShown {
            // The window or a notification shows the same.
            state.text = nil
            cancelSettling()
            panel?.orderOut(nil)
        } else if !state.isEmpty {
            show()
        } else if panel?.isVisible == true {
            // The last card fades out first.
            settle(to: 0)
        }
    }

    private func show() {
        let panel = panel ?? makePanel()
        self.panel = panel
        resize()
        panel.orderFrontRegardless()
    }

    /// The panel is clear and its cards hang from the top edge, so its size needs no animation: it grows
    /// before a card comes in and shrinks once what is left has moved up, so no card is ever cut off.
    private func resize() {
        guard let panel, let size = panel.contentView?.fittingSize, size.height > 0 else { return }
        if panel.isVisible && size.height < panel.frame.height {
            settle(to: size.height)
        } else {
            cancelSettling()
            place(panel, size: size)
        }
    }

    /// Counts from the moment the height changed: progress brings the presenter here many times a second,
    /// which must not put it off until the transfer ends.
    private func settle(to height: CGFloat) {
        guard settling?.height != height else { return }
        cancelSettling()
        settling = (height, Task { [weak self] in
            try? await Task.sleep(for: .milliseconds(600))
            guard !Task.isCancelled, let self, let panel = self.panel else { return }
            self.settling = nil
            if self.state.isEmpty {
                panel.orderOut(nil)
            } else if let size = panel.contentView?.fittingSize {
                self.place(panel, size: size)
            }
        })
    }

    private func cancelSettling() {
        settling?.task.cancel()
        settling = nil
    }

    private func makePanel() -> NSPanel {
        let panel = NSPanel(contentRect: NSRect(x: 0, y: 0, width: 360, height: 120),
                            styleMask: [.borderless, .nonactivatingPanel], backing: .buffered, defer: true)
        panel.isFloatingPanel = true
        panel.level = .floating
        panel.backgroundColor = .clear
        panel.isOpaque = false
        panel.hasShadow = false  // the glass draws its own
        panel.hidesOnDeactivate = false
        panel.collectionBehavior = [.canJoinAllSpaces, .fullScreenAuxiliary]
        let view = IncomingPanelView(state: state, answer: { [weak self] id, answer in self?.answer(id, answer) }, onDismissText: { [weak self] in
            self?.state.text = nil
            self?.update(windowInFront: IncomingPresenter.mainWindowInFront)
        }, onResize: { [weak self] in
            // After the layout that reports it.
            DispatchQueue.main.async { if self?.state.isEmpty == false { self?.resize() } }
        })
        let host = NSHostingView(rootView: view)
        // Only `place` sizes the panel. Without the intrinsic size, `fittingSize` is zero and the panel
        // sat just beyond the screen's right edge.
        host.sizingOptions = [.intrinsicContentSize]
        panel.contentView = host
        return panel
    }

    /// Where notifications appear.
    private func place(_ panel: NSPanel, size: NSSize) {
        let screen = NSScreen.screens.first { NSMouseInRect(NSEvent.mouseLocation, $0.frame, false) } ?? NSScreen.main
        guard let frame = screen?.visibleFrame else { return }
        panel.setFrame(NSRect(x: frame.maxX - size.width - 12, y: frame.maxY - size.height - 12, width: size.width, height: size.height), display: true)
    }
}

@MainActor
@Observable
private final class IncomingPanelState {
    var offers: [PendingOffer] = []
    var text: ReceivedItem?

    var isEmpty: Bool { offers.isEmpty && text == nil }
}

private struct IncomingPanelView: View {
    let state: IncomingPanelState
    let answer: (String, IncomingAnswer) -> Void
    let onDismissText: () -> Void
    let onResize: () -> Void

    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        VStack(spacing: 10) {
            ForEach(state.offers) { offer in
                IncomingCard(card: Live(id: offer.id, offer.transfer), onAnswer: { answer(offer.id, $0) })
                    // The card's tint is see-through; on the desktop it needs the glass
                    // beneath.
                    .glassBackground(in: .rect(cornerRadius: Corner.card))
                    .transition(.card)
            }
            if let text = state.text {
                ArrivedTextCard(item: text, onDismiss: onDismissText)
                    .transition(.card)
            }
        }
        .padding(12)
        .frame(width: 360)
        .fixedSize(horizontal: false, vertical: true)
        .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { _ in onResize() }
        .animation(reduceMotion ? nil : .snappy, value: state.offers.map(\.id))
        .animation(reduceMotion ? nil : .snappy, value: state.text?.id)
        // A root view taller than its window would be centered.
        .frame(minHeight: 0, maxHeight: .infinity, alignment: .top)
    }
}

struct ArrivedTextCard: View {
    let item: ReceivedItem
    var onDismiss: (() -> Void)?

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack {
                Label {
                    Text("From \(item.from)", comment: "Title of a received text; %@ is the sender's device name")
                } icon: {
                    Image(systemName: "text.alignleft").foregroundStyle(.tint)
                }
                .font(.headline)
                Spacer()
                if let onDismiss {
                    Button("Close", systemImage: "xmark", action: onDismiss)
                        .labelStyle(.iconOnly)
                        .buttonStyle(.borderless)
                }
            }
            Text(RenderedText.of(item, lines: 5))
                .lineLimit(5)
                .textSelection(.enabled)
                .frame(maxWidth: .infinity, alignment: .leading)
            HStack(spacing: 8) {
                Button {
                    RichTextBridge.copy(plain: item.plain ?? "", html: item.html)
                    onDismiss?()
                } label: {
                    Label("Copy", systemImage: "doc.on.doc")
                }
                .buttonStyle(.prominent)
                if item.html != nil {
                    Button("Without Formatting") {
                        RichTextBridge.copy(plain: item.plain ?? "", html: nil)
                        onDismiss?()
                    }
                    .glassButton()
                }
            }
        }
        .padding(16)
        .glassBackground(in: .rect(cornerRadius: Corner.card))
    }
}
