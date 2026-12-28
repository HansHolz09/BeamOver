import AppKit
import SwiftUI
import UniformTypeIdentifiers

struct MenuBarContent: View {
    static let width: CGFloat = 340

    @Bindable var draft: MenuBarDraft
    let sizing: MenuBarSizing
    let close: () -> Void

    @Environment(BeamOverEngine.self) private var engine
    @Environment(MacApp.self) private var app
    @Environment(\.fontResolutionContext) private var fontContext
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    @State private var dropTargeted = false
    /// Also where the window is limited by the screen.
    @State private var contentHeight: CGFloat = 0

    var body: some View {
        ScrollView {
            content
        }
        .scrollDisabled(!scrolls)
        .scrollIndicators(scrolls ? .automatic : .never)
        .scrollBounceBehavior(.basedOnSize)
        // No background of its own: the window is Liquid Glass (`MenuBarPanel`).
        .onDrop(of: DropContent.types, isTargeted: $dropTargeted) { providers in
            // The last received text, dragged and let go again right here.
            guard !providers.contains(where: { $0.hasItemConformingToTypeIdentifier(UTType.fromHistory.identifier) }) else { return false }
            Task {
                let drop = await DropContent.load(providers)
                draft.take(drop)
                show(problem: drop.folderNotice)
            }
            return true
        }
        .localSendPinPrompt(engine.localSend.pinQuestion)
    }

    private var scrolls: Bool { contentHeight > sizing.maxHeight }

    private var content: some View {
        VStack(alignment: .leading, spacing: 14) {
            header
            EveryoneForNowChip {
                close()
                app.showSettings(page: .receiving)
            }
            WiFiRestoreBanner()
            notices
            nearby
            dropZone
            transfers
            lastReceived
            Divider()
            footer
        }
        .padding(14)
        .frame(width: Self.width)
        .fixedSize(horizontal: false, vertical: true)
        // The window follows this view's height frame by frame, so the glass's lower edge and the
        // footer are always in step.
        .background(HeightReader(sizing: sizing))
        .onGeometryChange(for: CGFloat.self) { $0.size.height } action: { contentHeight = $0 }
        .animation(motion(.snappy), value: engine.cards.map(\.id) + engine.localSend.cards.map(\.id))
        // Byte updates don't animate here.
        .animation(motion(.snappy), value: (engine.cards + engine.localSend.cards).map(\.phase))
        .animation(motion(.snappy), value: draft.files.map(\.id))
        .animation(motion(.snappy), value: deviceIDs)
        .animation(motion(.snappy), value: draft.quickText)
        .animation(motion(.smooth), value: engine.history.items.first?.id)
        .animation(motion(.smooth), value: dropTargeted)
        .animation(motion(.smooth), value: WiFiRestoreBanner.shown)
        .animation(motion(.snappy), value: issues)
        .animation(motion(.snappy), value: findsNothing)
        .animation(motion(.smooth), value: engine.identity.receiveRules.everyoneUntilMillis)
    }

    /// Nothing moves while the window is closed, so it opens at its final size.
    private func motion(_ animation: Animation) -> Animation? {
        reduceMotion || !sizing.isOpen ? nil : animation
    }

    private var header: some View {
        HStack(spacing: 10) {
            Image(.menuBarGlyph)
                .resizable()
                .scaledToFit()
                .frame(width: 24, height: 17)
                .foregroundStyle(.tint)
            VStack(alignment: .leading, spacing: 0) {
                Text(verbatim: "BeamOver").font(.headline)
                Text("Visible as \(engine.identity.name)", comment: "Chip on the main screen; %@ is this device's name as others see it")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .lineLimit(1)
            }
            .accessibilityElement(children: .combine)
            Spacer(minLength: 0)
            Button {
                close()
                app.showSettings()
            } label: {
                Label("Settings…", systemImage: "gearshape")
                    .labelStyle(.iconOnly)
                    .font(.title3)
                    .frame(width: 32, height: 32)
                    .contentShape(.rect)
            }
            .buttonStyle(.borderless)
            .help(Text("Settings…"))
            // The symbol ends level with the cards below, its hit area reaches past them.
            .padding(.trailing, -6)
        }
    }

    private var issues: [ReadinessIssue] { app.readiness.issues(bluetooth: engine.ble.state) }
    private var findsNothing: Bool { app.readiness.findsNothing(bluetooth: engine.ble.state) }

    @ViewBuilder
    private var notices: some View {
        ForEach(issues) { issue in
            VStack(alignment: .leading, spacing: 8) {
                Label(issue.text, systemImage: issue.symbol)
                    .font(.caption)
                    .fixedSize(horizontal: false, vertical: true)
                if let action = issue.action {
                    Button(action) { issue.fix(ble: engine.ble) { app.readiness.refresh() } }
                        .controlSize(.small)
                }
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(10)
            .background(Color.fieldBackground, in: .rect(cornerRadius: 12))
            .transition(.unfolding())
        }
    }

    private var localSendDevices: [LocalSendDevice] { engine.localSendDevices }
    private var deviceIDs: [String] { engine.peers.map(\.id) + localSendDevices.map(\.id) }

    @ViewBuilder
    private var nearby: some View {
        if findsNothing && engine.peers.isEmpty && localSendDevices.isEmpty {
            Label("Without Bluetooth and a local network, BeamOver can't find any devices.", systemImage: "antenna.radiowaves.left.and.right.slash")
                .font(.caption)
                .foregroundStyle(.secondary)
        } else if engine.peers.isEmpty && localSendDevices.isEmpty {
            HStack(spacing: 12) {
                RadarView().frame(width: 44, height: 44)
                VStack(alignment: .leading, spacing: 2) {
                    Text("Looking for devices …").font(.subheadline.weight(.semibold))
                    Text("Open BeamOver on the other device.").font(.caption).foregroundStyle(.secondary)
                }
            }
        } else {
            DeviceGrid(columns: 3, spacing: 8, lineSpacing: 12) {
                ForEach(engine.peers) { peer in
                    DropPeerCell(target: .beamOver(peer), onSend: { send(to: .beamOver(peer)) }, onDrop: { send($0, to: .beamOver(peer)) })
                        .transition(.unfolding(.scale(scale: 0.5).combined(with: .opacity)))
                }
                ForEach(localSendDevices) { device in
                    DropPeerCell(target: .localSend(device), onSend: { send(to: .localSend(device)) }, onDrop: { send($0, to: .localSend(device)) })
                        .transition(.unfolding(.scale(scale: 0.5).combined(with: .opacity)))
                }
            }
            .animation(motion(.bouncy(duration: 0.45)), value: deviceIDs)
        }
    }

    private var dropZone: some View {
        VStack(alignment: .leading, spacing: 8) {
            if draft.files.isEmpty {
                QuickTextField(placeholder: String(localized: "Text to send", comment: "Placeholder of the quick text field in the menu bar"), text: $draft.quickText)
                Label("Drop files here, or onto a device.", systemImage: "arrow.down.doc")
                    .font(.caption)
                    .foregroundStyle(.secondary)
            } else {
                HStack {
                    Label(draft.files.count == 1 ? draft.files[0].name : L10n.files(draft.files.count), systemImage: "doc.on.doc")
                        .lineLimit(1)
                        .truncationMode(.middle)
                    Spacer()
                    Text(L10n.bytes(draft.files.reduce(0) { $0 + $1.size })).foregroundStyle(.secondary)
                    Button("Remove", systemImage: "xmark.circle.fill") { draft.files = [] }
                        .labelStyle(.iconOnly)
                        .buttonStyle(.borderless)
                }
                .font(.subheadline)
            }
            if let hint = draft.hint ?? (engine.sendsToNamesake ? L10n.namesake : nil) {
                Text(hint).font(.caption).foregroundStyle(.secondary).transition(.opacity)
            }
        }
        .padding(10)
        .background(dropTargeted ? Color.accentColor.opacity(0.12) : Color.fieldBackground, in: .rect(cornerRadius: 12))
        .overlay {
            if dropTargeted {
                RoundedRectangle(cornerRadius: 12).strokeBorder(Color.accentColor, style: StrokeStyle(lineWidth: 2, dash: [6, 4]))
            }
        }
    }

    @ViewBuilder
    private var transfers: some View {
        let cards = engine.cards + engine.localSend.cards
        if !cards.isEmpty {
            VStack(spacing: 8) {
                ForEach(engine.cards) { card in
                    IncomingCard(card: card,
                                 onAnswer: { engine.answer(sessionId: card.id, $0) },
                                 onCancel: { engine.cancelReceive(sessionId: card.id) })
                        .transition(.unfolding())
                }
                ForEach(engine.localSend.cards) { card in
                    IncomingCard(card: card,
                                 onAnswer: { engine.localSend.answer(sessionId: card.id, $0) },
                                 onCancel: { engine.localSend.cancelReceive(sessionId: card.id) })
                        .transition(.unfolding())
                }
            }
            .transition(.unfolding())
        }
    }

    @ViewBuilder
    private var lastReceived: some View {
        if let item = engine.history.items.first {
            VStack(alignment: .leading, spacing: 6) {
                Text(verbatim: "\(item.from) · \(item.time.formatted(date: .omitted, time: .shortened))")
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .frame(maxWidth: .infinity, alignment: .leading)
                    .contentShape(.rect)
                    .dragsOut(item)
                HStack(alignment: .top, spacing: 10) {
                    if item.isText {
                        Text(RenderedText.of(item)).lineLimit(3).frame(maxWidth: .infinity, alignment: .leading)
                            .contentShape(.rect)
                            .dragsOut(item)
                        Button("Copy", systemImage: "doc.on.doc") { RichTextBridge.copy(plain: item.plain ?? "", html: item.html) }
                            .labelStyle(.iconOnly)
                            .help(Text("Copy"))
                    } else {
                        Label(item.files.count == 1 ? item.files[0].name : L10n.files(item.files.count), systemImage: "arrow.down.doc")
                            .lineLimit(1)
                            .truncationMode(.middle)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .contentShape(.rect)
                            .dragsOut(item)
                        Button("Show in Finder", systemImage: "folder") { FileActions.reveal(item.files.map(\.url)) }
                            .labelStyle(.iconOnly)
                            .help(Text("Show in Finder"))
                    }
                }
                .font(.subheadline)
            }
            .padding(10)
            .background(Color.fieldBackground, in: .rect(cornerRadius: 12))
            .transition(.unfolding())
        }
    }

    private var footer: some View {
        HStack {
            Button {
                close()
                app.showMainWindow()
            } label: {
                Text("Open", comment: "Button: opens a received file in its app, or BeamOver's window")
            }
            Spacer()
            Button {
                NSApp.terminate(nil)
            } label: {
                Text("Quit", comment: "Menu bar window: quits BeamOver, as the Mac's own menus say it")
            }
        }
        .buttonStyle(.borderless)
        .font(.subheadline)
    }

    private func send(to target: SendTarget) {
        let content: OutgoingContent = draft.files.isEmpty ? .text(AttributedString(draft.quickText), fontContext) : .files(draft.files)
        show(problem: engine.send(content, to: target))
    }

    private func send(_ drop: DropContent, to target: SendTarget) {
        let problem: String? = if !drop.files.isEmpty {
            engine.send(.files(drop.files), to: target)
        } else if let text = drop.text {
            engine.send(.text(text, fontContext), to: target)
        } else {
            String(localized: "BeamOver can only send files and text.")
        }
        show(problem: drop.folderNotice ?? problem)
    }

    private func show(problem: String?) {
        withAnimation(motion(.smooth)) { draft.hint = problem }
        if let problem { Spoken.announce(problem) }
    }
}

/// SwiftUI lays out for the end of an animation at once (what `onGeometryChange` reports); only what it draws
/// moves in every frame, an AppKit view's frame included.
private struct HeightReader: NSViewRepresentable {
    let sizing: MenuBarSizing

    func makeNSView(context: Context) -> NSView { ReaderView(sizing: sizing) }
    func updateNSView(_ view: NSView, context: Context) {}

    private final class ReaderView: NSView {
        let sizing: MenuBarSizing

        init(sizing: MenuBarSizing) {
            self.sizing = sizing
            super.init(frame: .zero)
        }

        required init?(coder: NSCoder) { nil }

        override func hitTest(_ point: NSPoint) -> NSView? { nil }

        override func setFrameSize(_ newSize: NSSize) {
            super.setFrameSize(newSize)
            sizing.drawn(height: newSize.height)
        }
    }
}
