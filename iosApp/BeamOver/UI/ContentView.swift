import SwiftUI
import QuickLook
import CoreBluetooth
import BeamOverCore

struct ContentView: View {
    @Environment(BeamOverEngine.self) private var engine
    @Environment(\.fontResolutionContext) private var fontContext
    @Environment(\.scenePhase) private var scenePhase

    @State private var mode = ComposeMode.first
    @State private var text = AttributedString()
    @State private var selection = TextCursor()
    @State private var files: [OutgoingFile] = []
    @State private var showsSettings = false
    @State private var toast: String?
    @State private var confirmingClear = false
    @State private var drop = ScreenDrop.State()
    @State private var dropPlace = ScreenDrop.Place()
    @State private var preview: URL?
    @State private var readiness = Readiness()
    @State private var headerWidth: CGFloat = 0
    @State private var chipRowWidth: CGFloat = 0
    @State private var pastHistoryTop = false
    @State private var removingHistory = false
    @State private var dust = DustStage()
    /// Held here, not in its row: folding an iPhone Duo or turning an iPad moves the history to another
    /// column, which makes new rows and would close it.
    @State private var openedText: ReceivedItem?
    /// The screen has the inspector for the history column, shown or not (`columns`).
    @State private var takesHistory = false
    @State private var room = Room()
    /// Not just the bar of a connected keyboard.
    @State private var keyboardUp = false
    /// On an iPhone Duo half open like a laptop: how far down the fold reaches in the one column.
    @State private var foldBottom: CGFloat = 0
    @State private var cameraBelow: CGFloat?
    @Environment(\.horizontalSizeClass) private var sizeClass
    @Environment(\.verticalSizeClass) private var verticalSizeClass
    @Environment(\.sideBarEdge) private var sideBarEdge

    private var wide: Bool { sizeClass == .regular && verticalSizeClass == .regular && room.isWide && !Self.forceSingleColumn }
    /// A bar at the side (iPhone Duo, except open and upright) means none at the top.
    private var hasSideBar: Bool { sideBarEdge != nil }
    /// Nothing with the camera below.
    private var sideBarTaken: CGFloat { hasSideBar && !wide && cameraBelow == nil ? sideBarHeight(verticalSizeClass) : 0 }
    /// How much narrower what scrolls past a camera at the bottom is; its region has its own margin.
    private var cameraInset: CGFloat { hasSideBar && !wide && cameraBelow != nil ? max(0, room.sideInset - columnPadding) : 0 }
    private var mayTakeHistory: Bool { sizeClass == .regular && verticalSizeClass == .regular || hasSideBar }
    private static let sectionSpacing: CGFloat = 24
    private static let headerSpacing: CGFloat = 12

    /// `-forceSingleColumn YES` (debug builds): the one-column layout on any width.
    private static let forceSingleColumn: Bool = {
        #if DEBUG
        UserDefaults.standard.bool(forKey: "forceSingleColumn")
        #else
        false
        #endif
    }()

    var body: some View {
        @Bindable var engine = engine
        NavigationStack {
            columns
            .scrollDismissesKeyboard(.interactively)
            // A title would bring back the bar at the top beside a bar at the side.
            .navigationTitle(wide || hasSideBar ? Text(verbatim: "") : Text(verbatim: "BeamOver"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                // Without this button the bar at the side holds nothing but the clock, and the
                // content gets its room; the visibility chip does the same.
                if hasSideBar && wide {
                    ToolbarItem(placement: .topBarTrailing) {
                        Button("Settings", systemImage: "gearshape") { showsSettings = true }
                    }
                } else if wide {
                    if #available(iOS 26.0, *) {
                        titleItem.sharedBackgroundVisibility(.hidden)
                    } else {
                        titleItem
                    }
                }
            }
        }
        // Around the screen where the composer is scrolled out of view, so a drop that will be taken shows.
        .overlay { if drop.isTargeted && !dropPlace.showsComposer { DropHighlight().padding(8) } }
        .animation(.smooth(duration: 0.2), value: drop)
        // Over the whole screen: the dust flies from a card into the history column.
        .dustScope(dust)
        // Measured with the history column, so showing it doesn't take the width that decides it.
        .onGeometryChange(for: Room.self) { Room($0) } action: { new in
            // Unanimated: an animated switch lays the main column out at every width in between,
            // down to next to nothing. iPadOS also switches it in the background for its app
            // switcher pictures and may suspend it halfway, with the column left squeezed.
            var transaction = Transaction()
            transaction.disablesAnimations = true
            withTransaction(transaction) { room = new }
        }
        .sheet(item: $engine.arrivedText) { item in
            TextDetailSheet(item: item) { edit(item) }.barOnTop().overHistory(room.isBook)
        }
        .sheet(item: $openedText) { item in
            TextDetailSheet(item: item) { edit(item) }.barOnTop().overHistory(room.isBook)
        }
        .sheet(item: $engine.airDropHint) { AirDropHintSheet(hint: $0, tall: hasSideBar).barOnTop().overHistory(room.isBook) }
        .sheet(isPresented: $showsSettings) { SettingsView().barOnTop() }
        .localSendPinPrompt(engine.localSend.pinQuestion)
        .quickLookPreview($preview)
        .overlay(alignment: .bottom) { if !room.isBook { toastView } }
        .onChange(of: engine.sharedVersion) { consumeShared() }
        .onAppear {
            consumeShared()
            // What was looked for while the system's question was open was refused.
            readiness.onLocalNetworkAllowed = { [engine] in Task { await engine.refreshDevices() } }
        }
        .onChange(of: scenePhase, initial: true) { _, phase in
            if phase == .active { readiness.refresh() }
        }
        .onChange(of: engine.isTransferring, initial: true) { _, active in readiness.transferring(active) }
    }

    private var titleItem: some ToolbarContent {
        ToolbarItem(placement: .topBarLeading) {
            Text(verbatim: "BeamOver")
                .font(.title3.weight(.semibold))
                // The bar would otherwise shorten it to "H…".
                .fixedSize()
                .padding(.leading, 12)
                .accessibilityAddTraits(.isHeader)
        }
    }

    private var columns: some View {
        ScrollViewReader { scroll in
            if takesHistory {
                column(scroll).inspector(isPresented: .constant(wide)) { historyColumn }
            } else {
                column(scroll)
            }
        }
        // Only after the first layout, and never on a screen without room for it: SwiftUI (iOS 27.3)
        // may otherwise neither keep the column clear of the keyboard nor pass on to the composer's
        // editor what the code writes (docs/TECHNICAL.md › iPhone Duo). Not while someone types: the
        // column is made anew, and the keyboard would close.
        .task(id: mayTakeHistory && !keyboardUp) { if mayTakeHistory && !keyboardUp { takesHistory = true } }
    }

    private func column(_ scroll: ScrollViewProxy) -> some View {
        ScrollView {
            VStack(alignment: .leading, spacing: Self.sectionSpacing) {
                SideBarStack(spacing: Self.sectionSpacing, edge: sideBarEdge ?? .trailing, inset: cameraInset > 0 ? cameraInset : room.sideInset,
                             clearance: max(0, sideBarTaken - topPadding),
                             below: cameraInset > 0 ? (cameraBelow ?? .infinity) - topPadding : .infinity) {
                    if !chipInHeader && showsChip { visibility }
                    EveryoneForNowChip { showsSettings = true }
                        .transition(.blurReplace)
                    banners
                    nearbyHeader.besideSideBar()
                    nearby.belowSideBar(gap: Self.headerSpacing)
                    // Above the composer, so an offer to accept is in view without
                    // scrolling.
                    IncomingCards(dust: dust)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                // Half open like a laptop, an iPhone Duo shows the composer on the lower half,
                // below the fold.
                .frame(minHeight: wide ? 0 : max(0, foldBottom - topPadding - Self.sectionSpacing), alignment: .top)
                ComposerView(mode: $mode, text: $text, selection: $selection, files: $files, notify: show, keyboardUp: keyboardUp,
                             covered: sideBarTaken) {
                    withAnimation(.smooth(duration: 0.3)) { scroll.scrollTo(ComposerView.editorPage) }
                }
                    // The text editor would take a drop for itself (a text file as its
                    // text) and leave the highlight on.
                    .allowsHitTesting(!drop.isDragging)
                    .overlay { if drop.isTargeted { DropHighlight() } }
                    .animation(.smooth(duration: 0.2), value: drop)
                    .composerForDrops(dropPlace)
                    .padding(sideBarEdge == .leading ? .leading : .trailing, cameraInset)
                if !wide { received.padding(sideBarEdge == .leading ? .leading : .trailing, cameraInset) }
            }
            .padding(.horizontal, columnPadding)
            .padding(.top, topPadding)
            .padding(.bottom, 40)
            .animations(cards: cards, history: engine.history.items, unanimatedHistory: pastHistoryTop && !removingHistory,
                        issues: issues, lacksWifi: readiness.lacksWifi)
            .animation(.smooth, value: engine.identity.receiveRules.everyoneUntilMillis)
        }
        .keepsHistoryPlace(pastTop: !wide && pastHistoryTop, removing: removingHistory)
        .underSideBar(wide ? nil : sideBarEdge)
        .onGeometryChange(for: Bool.self) { $0.safeAreaInsets.bottom > KeyboardRoom.keyboard } action: { keyboardUp = $0 }
        .onGeometryChange(for: CGFloat.self) { ($0.fold(.horizontal, bent: true)?.maxY ?? 0).rounded() } action: { new in
            withAnimation(.smooth) { foldBottom = new }
        }
        // Over its own half where the screen folds between the columns, not across the fold.
        .overlay(alignment: .bottom) { if room.isBook { toastView } }
        .takesDrops($drop, place: dropPlace, take: take)
        .refreshable { await engine.refreshDevices() }
        // On this column, as a closed inspector may cover a background behind both.
        .background {
            Color.screenBackground
                // Here, as this alone fills the whole screen, with a keyboard too.
                .onGeometryChange(for: CGFloat?.self) { $0.cameraBelow } action: { cameraBelow = $0 }
                .ignoresSafeArea()
        }
    }

    private var historyColumn: some View {
        ScrollView {
            VStack(spacing: 0) {
                received
                    .padding(.horizontal, 20)
                    .padding(.top, topPadding)
                    .padding(.bottom, 40)
                if engine.history.items.isEmpty { EmptyHistory().transition(.unfolding(.opacity)) }
            }
                .animations(cards: cards, history: engine.history.items, unanimatedHistory: pastHistoryTop && !removingHistory,
                            issues: issues, lacksWifi: readiness.lacksWifi)
        }
        .keepsHistoryPlace(pastTop: wide && pastHistoryTop, removing: removingHistory)
        .takesDrops($drop, place: ScreenDrop.Place(), take: take)
        .cardsStandOut()
        // Bent, the system puts the column at the fold anyway, so folding it like a book moves nothing.
        .inspectorColumnWidth(min: 320, ideal: room.besideFold ?? 380, max: max(460, room.besideFold ?? 0))
        .toolbar {
            // Only with the column: a toolbar declared here outlives the hidden inspector.
            if wide && !hasSideBar {
                ToolbarItem(placement: .primaryAction) { visibilityChip(inBar: true).lineLimit(1) }
            }
        }
    }

    private var columnPadding: CGFloat { wide ? 24 : 20 }
    private var topPadding: CGFloat { wide ? 12 : hasSideBar ? 26 : 0 }

    private var cards: [Live<IncomingTransfer>] { engine.cards + engine.localSend.cards }

    private var visibility: some View { visibilityChip(inBar: false) }

    private var showsChip: Bool { !wide || hasSideBar }

    @ViewBuilder
    private func visibilityChip(inBar: Bool) -> some View {
        let chip = Button {
            showsSettings = true
        } label: {
            HStack(spacing: 8) {
                Label {
                    Text("Visible as \(Text(engine.identity.name).bold())", comment: "Chip on the main screen; %@ is this device's name as others see it")
                } icon: {
                    Image(systemName: "dot.radiowaves.left.and.right")
                }
                if !(hasSideBar && wide) {
                    Image(systemName: "gearshape")
                        .foregroundStyle(.secondary)
                }
            }
            // A toolbar shows labels as icons only.
            .labelStyle(.titleAndIcon)
            .font(.subheadline)
        }
        .accessibilityLabel(Text("Visible as \(engine.identity.name)", comment: "Chip on the main screen; %@ is this device's name as others see it"))
        .accessibilityHint(Text("Opens the settings."))
        // A bar draws the glass itself, and its own style would show only the icon.
        if inBar { chip.buttonStyle(.plain).padding(.horizontal, 10) } else { chip.glassCapsuleButton() }
    }

    /// Measured, not a ViewThatFits: one more thing that keeps an `.inspector` from working with the
    /// composer's editor (docs/TECHNICAL.md › iPhone Duo).
    private var nearbyHeader: some View {
        let title = Text("Nearby", comment: "Section title: devices in Bluetooth range").font(.title3.bold())
        // Unwrapped and at full width, so the chip only takes this row when it truly fits.
        let chip = visibility.lineLimit(1).fixedSize()
        return HStack(spacing: 12) {
            title.frame(maxWidth: .infinity, alignment: .leading)
            if showsChip && chipInHeader { chip }
        }
        .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { headerWidth = $0 }
        .background {
            if showsChip {
                HStack(spacing: 24) { title; chip }.fixedSize().hidden()
                    .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { chipRowWidth = $0 }
            }
        }
    }

    private var chipInHeader: Bool { chipRowWidth <= headerWidth }

    private var issues: [ReadinessIssue] {
        #if DEBUG
        if PreviewUi.peers != nil { return [] }  // a simulator has no Bluetooth
        #endif
        return readiness.issues(bluetooth: engine.ble.state)
    }

    @ViewBuilder
    private var banners: some View {
        // Without Bluetooth nothing goes to nearby devices either; the device list says so.
        let lacksWifi = readiness.lacksWifi && mode == .files && !readiness.findsNothing(bluetooth: engine.ble.state)
        if !issues.isEmpty || lacksWifi {
            VStack(spacing: 10) {
                ForEach(issues) { issue in
                    Notice(symbol: issue.symbol, text: issue.text, action: issue.action) { fix(issue) }
                        .transition(.card)
                }
                if lacksWifi {
                    Notice(symbol: "wifi.slash",
                           text: String(localized: "No Wi-Fi network. Files still go directly to nearby devices as long as Wi-Fi is on."))
                        .transition(.card)
                }
            }
            .transition(.opacity)
        }
    }

    @ViewBuilder
    private var nearby: some View {
        ZStack(alignment: .topLeading) {
            Group {
                if readiness.findsNothing(bluetooth: engine.ble.state) && localSendDevices.isEmpty && peers.isEmpty {
                    NothingToFindHint()
                } else if peers.isEmpty && localSendDevices.isEmpty {
                    LookingHint()
                } else {
                    peerList
                }
            }
            .transition(.blurReplace)
        }
        .animation(.smooth, value: peers.isEmpty && localSendDevices.isEmpty)
        .animation(.smooth, value: readiness.findsNothing(bluetooth: engine.ble.state))
    }

    private var peers: [NearbyPeer] {
        #if DEBUG
        if let samples = PreviewUi.peers { return samples }
        #endif
        return engine.peers
    }

    private var localSendDevices: [LocalSendDevice] {
        #if DEBUG
        if PreviewUi.peers != nil { return [] }
        #endif
        return engine.localSendDevices
    }

    private static let bubbleRoom: CGFloat = 10

    private var peerList: some View {
        ScrollView(.horizontal, showsIndicators: false) {
            HStack(alignment: .top, spacing: 14) {
                ForEach(peers) { peer in
                    DropPeerCell(target: .beamOver(peer), onSend: { send(to: .beamOver(peer)) }, onDrop: { send($0, to: .beamOver(peer)) })
                        .dustBubble(peer.id, name: peer.name)
                }
                ForEach(localSendDevices) { device in
                    DropPeerCell(target: .localSend(device), onSend: { send(to: .localSend(device)) }, onDrop: { send($0, to: .localSend(device)) })
                        .dustBubble(device.id, name: device.name)
                }
            }
            .animation(.bouncy(duration: 0.45), value: peers.map(\.id) + localSendDevices.map(\.id))
        }
        .contentMargins(.vertical, 4 + Self.bubbleRoom, for: .scrollContent)
        .contentMargins(.horizontal, columnPadding, for: .scrollContent)
        .scrollClipDisabled()
        // On an open iPhone Duo the bubbles end where the other column begins. (A clip of its own: a
        // scroll view's reaches out under the bar.)
        .clipShape(.rect.inset(by: hasSideBar && wide ? 0 : -2000))
        .padding(.vertical, -Self.bubbleRoom)
        .padding(.horizontal, -columnPadding)
    }

    @ViewBuilder
    private var received: some View {
        if !engine.history.items.isEmpty {
            VStack(alignment: .leading, spacing: 12) {
                HStack {
                    Text("Received", comment: "Section title: the history of received texts and files").font(.title3.bold())
                    Spacer()
                    Button("Clear All", role: .destructive) { confirmingClear = true }
                    .font(.subheadline)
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
                // Level with "Nearby" and the chip beside it, where no bar holds the chip.
                .frame(minHeight: wide && hasSideBar ? 32 : nil)
                .reportsScrolledPast($pastHistoryTop)
                ForEach(engine.history.items) { item in
                    ReceivedCard(item: item, onEdit: { edit(item) }, onPreview: { preview = $0 }, onShow: { openedText = item }) {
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
        let content: OutgoingContent = mode == .text ? .text(text, fontContext) : .files(files)
        let sending = engine.isSending(to: target)
        let problem = engine.send(content, to: target)
        if !sending { Feedback.notify(problem == nil ? .start : .refused) }
        if let problem { show(problem) }
    }

    private func send(_ drop: DropContent, to target: SendTarget) {
        var problem: String?
        if !drop.isEmpty {
            let sending = engine.isSending(to: target)
            problem = engine.send(drop.files.isEmpty ? .text(drop.text ?? AttributedString(), fontContext) : .files(drop.files), to: target)
            if !sending { Feedback.notify(problem == nil ? .start : .refused) }
        }
        if let message = drop.notice ?? problem { show(message) }
    }

    private func take(_ drop: DropContent) {
        if !drop.files.isEmpty {
            withMotion(.smooth) {
                files.append(contentsOf: drop.files.filter { new in !files.contains { $0.url == new.url } })
                mode = .files
            }
        } else if var dropped = drop.text {
            BeamOverTextFormatting.constrain(&dropped)
            text = text.characters.isEmpty ? dropped : text + AttributedString("\n") + dropped
            selection = TextCursor()
            withMotion(.smooth) { mode = .text }
        }
        if let message = drop.notice { show(message) }
    }

    private func edit(_ item: ReceivedItem) {
        text = item.html.map(RichTextBridge.attributed(html:)) ?? AttributedString(item.plain ?? "")
        selection = TextCursor()
        withMotion(.smooth) { mode = .text }
        engine.arrivedText = nil
    }

    private func fix(_ issue: ReadinessIssue) {
        switch issue {
        case .bluetoothOff:
            engine.ble.showPowerAlert()
        case .bluetoothDenied, .localNetworkDenied:
            if let url = URL(string: UIApplication.openSettingsURLString) { UIApplication.shared.open(url) }
        case .bluetoothRestricted, .bluetoothUnsupported, .wifiOff, .wifiOffToo:  // wifiOff: Mac only
            break
        }
    }

    private func consumeShared() {
        #if DEBUG
        if PreviewUi.shows("draft"), text.characters.isEmpty { text = AttributedString(PreviewUi.draft) }
        #endif
        guard let shared = engine.shared else { return }
        engine.shared = nil
        switch shared {
        case .text(let value):
            text = value; selection = TextCursor(); mode = .text
        case .files(let value):
            files = value; mode = .files
        }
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
    func animations(cards: [Live<IncomingTransfer>], history: [ReceivedItem], unanimatedHistory: Bool,
                    issues: [ReadinessIssue], lacksWifi: Bool) -> some View {
        animation(.smooth(duration: 0.5), value: cards.map(\.id))
            // Byte updates do not animate here, each card draws its own progress.
            .animation(.snappy, value: cards.map(\.phase))
            // Unanimated while the reader is below the history's top: `keepsHistoryPlace` keeps
            // what is in view where it is.
            .animation(unanimatedHistory ? nil : .smooth, value: history)
            .animation(.smooth, value: issues)
            .animation(.smooth, value: lacksWifi)
    }
}

private extension View {
    /// Before iOS 26 an inspector is as white as the cards in it.
    @ViewBuilder
    func cardsStandOut() -> some View {
        if #available(iOS 26.0, *) { self } else { background(Color.screenBackground.ignoresSafeArea()) }
    }
}
