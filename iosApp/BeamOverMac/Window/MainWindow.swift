import AppKit
import QuickLook
import SwiftUI
import UniformTypeIdentifiers

struct MainWindow: View {
    static let id = "main"
    private static let frameName = "BeamOverMainWindow"
    /// The height is only close: `fitsWindowHeight` sets it as the window opens.
    static let defaultSize = CGSize(width: 980, height: 600)

    @Environment(BeamOverEngine.self) private var engine
    @Environment(Composer.self) private var composer
    @Environment(\.fontResolutionContext) private var fontContext
    @Environment(\.openSettings) private var openSettings
    @Environment(MacApp.self) private var app

    @State private var toast: String?
    @State private var confirmingClear = false
    @State private var preview: URL?
    @State private var downloadsDenied = false
    @State private var drop = ScreenDrop.State()
    @State private var dropPlace = ScreenDrop.Place()
    /// Known before the window is: a column that came in only then would move everything as it opens.
    @State private var wide = WindowFrameStore.width(of: Self.frameName, default: Self.defaultSize.width) >= Self.twoColumns && !Self.forceSingleColumn
    @State private var pastHistoryTop = false
    @State private var removingHistory = false
    @State private var dust = DustStage()

    private static let twoColumns: CGFloat = 860

    /// `-forceSingleColumn YES` (debug builds): the one-column layout at any width.
    private static let forceSingleColumn: Bool = {
        #if DEBUG
        UserDefaults.standard.bool(forKey: "forceSingleColumn")
        #else
        false
        #endif
    }()

    var body: some View {
        @Bindable var engine = engine
        columns
            .background(Color.screenBackground)
            .frame(minWidth: 520, minHeight: 440)
            .remembersWindowFrame(as: Self.frameName, default: Self.defaultSize)
            // The title stays for the Window menu, but `titleItem` shows it: AppKit's own keeps
            // about 160 points free, which at the narrowest window pushed the chip into the
            // overflow menu.
            .navigationTitle(Text(verbatim: "BeamOver"))
            .hidesToolbarTitle()
            .toolbarBackground(.visible, for: .windowToolbar)
            .toolbar {
                if #available(macOS 26.0, *) {
                    titleItem.sharedBackgroundVisibility(.hidden)
                } else {
                    titleItem
                }
                if !wide { toolbar }
            }
            .takesDrops($drop, place: dropPlace, take: take)
            .overlay { if drop.isTargeted { DropHighlight(cornerRadius: Corner.field).padding(8) } }
            .animation(.smooth(duration: 0.2), value: drop)
            .sheet(item: $engine.arrivedText) { item in
                TextDetailSheet(item: item) { edit(item) }
            }
            .sheet(item: $engine.airDropHint) { AirDropHintSheet(hint: $0) }
            .localSendPinPrompt(engine.localSend.pinQuestion)
            .quickLookPreview($preview)
            .alert(Text("BeamOver can't open files in your Downloads folder."), isPresented: $downloadsDenied) {
                Button("Open System Settings") { SystemSettings.open(SystemSettings.filesAndFolders) }
                Button("Cancel", role: .cancel) {}
            } message: {
                Text("To preview received files, allow BeamOver access to the Downloads folder in System Settings › Privacy & Security › Files & Folders.")
            }
            .overlay(alignment: .bottom) { toastView }
            .onChange(of: composer.notice, initial: true) {
                guard let notice = composer.notice else { return }
                composer.notice = nil
                show(notice)
            }
            // Over the whole window: the dust flies from a card into the history column.
            .dustScope(dust)
            .onAppear { readiness.refresh() }
            .onReceive(NotificationCenter.default.publisher(for: NSApplication.didBecomeActiveNotification)) { _ in readiness.refresh() }
    }

    private var cards: [Live<IncomingTransfer>] { engine.cards + engine.localSend.cards }

    private var columns: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 24) {
                banners
                nearby
                // Above the composer: an offer to accept stays in view in a low window.
                IncomingCards(dust: dust)
                composerCard.composerForDrops(dropPlace)
                if !wide { received }
            }
            .frame(maxWidth: 680)
            .padding(.horizontal, 24)
            .padding(.vertical, 20)
            .frame(maxWidth: .infinity)
        }
        .keepsHistoryPlace(pastTop: !wide && pastHistoryTop, removing: removingHistory)
        .inspector(isPresented: .constant(wide)) {
            historyColumn
                .inspectorColumnWidth(360)
                .toolbar { if wide { toolbar } }
        }
        .onWindowWidthChange { width, live in
            // Only the change of `wide` is state: an animated transaction per step of a resize made
            // the device bubbles lag behind the window's edge.
            let new = width >= Self.twoColumns && !Self.forceSingleColumn
            guard new != wide else { return }
            // Animated only while the user drags: when the window first lays out, before its saved
            // frame applies, or zooms, the column is simply there.
            withAnimation(live ? .smooth : nil) { wide = new }
        }
        .animation(.smooth(duration: 0.5), value: cards.map(\.id))
        .animation(.snappy, value: cards.map(\.phase))
        .animation(.smooth, value: engine.peers.map(\.id) + localSendDevices.map(\.id))
        // Unanimated while the reader is below the history's top: `keepsHistoryPlace` keeps what is in
        // view where it is.
        .animation(pastHistoryTop && !removingHistory ? nil : .smooth, value: engine.history.items)
        .animation(.smooth, value: issues)
        .animation(.smooth, value: readiness.lacksWifi)
        .animation(.smooth, value: WiFiRestoreBanner.shown)
        .animation(.smooth, value: engine.identity.receiveRules.everyoneUntilMillis)
    }

    private var historyColumn: some View {
        ScrollView {
            VStack(spacing: 0) {
                received.padding(20)
                if engine.history.items.isEmpty { EmptyHistory().transition(.unfolding(.opacity)) }
            }
            .animation(pastHistoryTop && !removingHistory ? nil : .smooth, value: engine.history.items)
        }
        .keepsHistoryPlace(pastTop: wide && pastHistoryTop, removing: removingHistory)
    }

    private var titleItem: some ToolbarContent {
        ToolbarItem(placement: .navigation) {
            Text(verbatim: "BeamOver")
                .font(.title3.weight(.semibold))
                .padding(.leading, 4)
                .accessibilityAddTraits(.isHeader)
        }
    }

    @ToolbarContentBuilder
    private var toolbar: some ToolbarContent {
        if #available(macOS 26.0, *) { ToolbarSpacer(.flexible) }
        ToolbarItem(placement: .primaryAction) {
            Button {
                Task { await engine.refreshDevices() }
            } label: {
                Label("Search for Devices", systemImage: "arrow.clockwise")
            }
            .help(Text("Search for Devices"))
        }
        // Its own glass, not one group with the chip.
        if #available(macOS 26.0, *) { ToolbarSpacer(.fixed, placement: .primaryAction) }
        ToolbarItem(placement: .primaryAction) {
            Button { openSettings() } label: {
                Label {
                    // A very long name gives way, so the chip doesn't go into the toolbar's
                    // overflow menu.
                    Text("Visible as \(Text(engine.identity.name).bold())", comment: "Chip on the main screen; %@ is this device's name as others see it")
                        .lineLimit(1)
                        .truncationMode(.tail)
                        .frame(maxWidth: 240)
                } icon: {
                    Image(systemName: "dot.radiowaves.left.and.right")
                }
                .labelStyle(.titleAndIcon)
            }
            .help(Text("Opens the settings."))
        }
    }

    private var readiness: Readiness { app.readiness }
    private var issues: [ReadinessIssue] { readiness.issues(bluetooth: engine.ble.state) }

    @ViewBuilder
    private var banners: some View {
        EveryoneForNowChip { app.showSettings(page: .receiving) }
            .transition(.blurReplace)
        WiFiRestoreBanner()
        // Without Bluetooth nothing goes to nearby devices either; the device list says so.
        let lacksNetwork = readiness.lacksWifi && !readiness.wifiOff && !readiness.findsNothing(bluetooth: engine.ble.state)
        if !issues.isEmpty || lacksNetwork {
            VStack(spacing: 10) {
                ForEach(issues) { issue in
                    Notice(symbol: issue.symbol, text: issue.text, action: issue.action) { issue.fix(ble: engine.ble) { readiness.refresh() } }
                        .transition(.card)
                }
                if lacksNetwork {
                    Group {
                        if HotspotJoiner.canJoinWithoutLocation && !WiFiLocation.shared.granted {
                            Notice(symbol: "wifi.slash",
                                   text: String(localized: "This Mac isn't on a network. Files still go directly to nearby Apple devices; for larger files to Android devices, BeamOver needs Location access."),
                                   action: String(localized: "Settings")) { app.showSettings(page: .connections) }
                        } else {
                            Notice(symbol: "wifi.slash", text: String(localized: "This Mac isn't on a network. Files still go directly to nearby devices."))
                        }
                    }
                    .transition(.card)
                }
            }
        }
    }

    private var localSendDevices: [LocalSendDevice] { engine.localSendDevices }

    private var nearby: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("Nearby", comment: "Section title: devices in Bluetooth range").font(.title3.bold())
            // At least as tall as a row of devices: the first one found doesn't push the composer
            // down, and the window's default height (`fitsWindowHeight`) fits both.
            ZStack(alignment: .topLeading) {
                PeerBubble(localSend: LocalSendDevice(id: "", fingerprint: "", name: "BeamOver"), state: nil)
                    .padding(.vertical, 4)
                    .hidden()
                if readiness.findsNothing(bluetooth: engine.ble.state) && localSendDevices.isEmpty && engine.peers.isEmpty {
                    NothingToFindHint()
                } else if engine.peers.isEmpty && localSendDevices.isEmpty {
                    LookingHint()
                } else {
                    peerGrid
                }
            }
            .transition(.blurReplace)
        }
        .animation(.smooth, value: engine.peers.isEmpty && localSendDevices.isEmpty)
        .animation(.smooth, value: readiness.findsNothing(bluetooth: engine.ble.state))
        .onAppear { engine.beginSearching() }
        .onDisappear { engine.endSearching() }
    }

    /// Not an adaptive grid: that spread its columns over the width and moved every bubble whenever their
    /// number changed.
    private var peerGrid: some View {
        FlowLayout(spacing: 14, lineSpacing: 16) {
            ForEach(engine.peers) { peer in
                DropPeerCell(target: .beamOver(peer), onSend: { send(to: .beamOver(peer)) }, onDrop: { send($0, to: .beamOver(peer)) })
                    .dustBubble(peer.id, name: peer.name)
            }
            ForEach(localSendDevices) { device in
                DropPeerCell(target: .localSend(device), onSend: { send(to: .localSend(device)) }, onDrop: { send($0, to: .localSend(device)) })
                    .dustBubble(device.id, name: device.name)
            }
        }
        .padding(.vertical, 4)
        .animation(.bouncy(duration: 0.45), value: engine.peers.map(\.id) + localSendDevices.map(\.id))
    }

    private var composerCard: some View {
        @Bindable var composer = composer
        return ComposerView(mode: $composer.mode, text: $composer.text, selection: $composer.selection, files: $composer.files, notify: show)
            .fitsWindowHeight(as: Self.frameName, active: composer.mode == .first && (composer.mode == .text || composer.files.isEmpty) && cards.isEmpty)
    }

    @ViewBuilder
    private var received: some View {
        if !engine.history.items.isEmpty {
            VStack(alignment: .leading, spacing: 12) {
                HStack(spacing: 18) {
                    Text("Received", comment: "Section title: the history of received texts and files").font(.title3.bold())
                    Spacer()
                    // Revealing ~/Downloads would only select it in the home folder.
                    Button("Open Downloads Folder", systemImage: "arrow.down.circle") { FileActions.open(ReceivedFolder.url) }
                        .labelStyle(.iconOnly)
                        .buttonStyle(.borderless)
                        .help(Text("Open Downloads Folder"))
                    Button("Clear All", role: .destructive) { confirmingClear = true }
                    .buttonStyle(.borderless)
                    // Received texts live nowhere else: one stray tap must not take them
                    // all.
                    .confirmationDialog(Text("Clear the history?"), isPresented: $confirmingClear, titleVisibility: .visible) {
                        Button("Clear All", role: .destructive) {
                            dust.leaveVisibleEntries { removeFromHistory($removingHistory) { engine.history.clear() } }
                        }
                    } message: {
                        Text(L10n.clearHistoryNote)
                    }
                }
                .reportsScrolledPast($pastHistoryTop)
                ForEach(engine.history.items) { item in
                    ReceivedCard(item: item, onEdit: { edit(item) }, onPreview: { showPreview($0) }) {
                        dust.leave([.entry(item.id)]) { removeFromHistory($removingHistory) { engine.history.remove(item) } }
                    }
                    .equatable()
                    .dustItem(.entry(item.id))
                    .transition(.asymmetric(insertion: .card,
                                            removal: .scale(scale: 0.9).combined(with: .opacity)))
                }
            }
            .transition(.opacity)
        }
    }

    private var toastView: some View {
        ZStack {
            if let text = toast ?? (engine.sendsToNamesake ? L10n.namesake : nil) {
                Toast(text: text)
                    .padding(.bottom, 24)
                    .transition(.rising)
            }
        }
        .animation(.default, value: engine.sendsToNamesake)
        .onChange(of: engine.sendsToNamesake) { _, warns in if warns { Spoken.announce(L10n.namesake) } }
    }

    private func send(to target: SendTarget) {
        if let problem = engine.send(composer.content(in: fontContext), to: target) { show(problem) }
    }

    private func send(_ drop: DropContent, to target: SendTarget) {
        let problem: String? = if !drop.files.isEmpty {
            engine.send(.files(drop.files), to: target)
        } else if let text = drop.text {
            engine.send(.text(text, fontContext), to: target)
        } else {
            String(localized: "BeamOver can only send files and text.")
        }
        if let message = drop.folderNotice ?? problem { show(message) }
    }

    private func take(_ drop: DropContent) {
        if !drop.files.isEmpty {
            composer.add(drop.files)
        } else if let text = drop.text {
            composer.append(text)
        }
        if let message = drop.folderNotice ?? (drop.files.isEmpty && drop.text == nil ? String(localized: "BeamOver can only send files and text.") : nil) {
            show(message)
        }
    }

    /// Quick Look fails silently without access to the Downloads folder, so BeamOver opens the file itself
    /// first, which is what makes macOS ask.
    private func showPreview(_ url: URL) {
        Task {
            if await DownloadsAccess.canRead(url) {
                preview = url
            } else {
                downloadsDenied = true
            }
        }
    }

    private func edit(_ item: ReceivedItem) {
        composer.setText(item.html.map(RichTextBridge.attributed(html:)) ?? AttributedString(item.plain ?? ""))
        engine.arrivedText = nil
    }

    private func show(_ message: String) {
        withAnimation { toast = message }
        Spoken.announce(message)
        Task {
            try? await Task.sleep(for: .seconds(2.2))
            withAnimation { if toast == message { toast = nil } }
        }
    }
}

private extension View {
    @ViewBuilder
    func hidesToolbarTitle() -> some View {
        if #available(macOS 15.0, *) { toolbar(removing: .title) } else { background(TitleHider()) }
    }
}

/// Before macOS 15 only AppKit can hide a window's title and keep it in the Window menu.
private struct TitleHider: NSViewRepresentable {
    func makeNSView(context: Context) -> NSView { HiderView() }
    func updateNSView(_ view: NSView, context: Context) {}

    private final class HiderView: NSView {
        private var observer: NSKeyValueObservation?

        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            // SwiftUI sets it again with its toolbar.
            observer = window?.observe(\.titleVisibility, options: .initial) { window, _ in
                MainActor.assumeIsolated { if window.titleVisibility != .hidden { window.titleVisibility = .hidden } }
            }
        }
    }
}
