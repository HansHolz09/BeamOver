import SwiftUI
import CoreBluetooth

struct ShareView: View {
    let model: ShareModel

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    #if os(iOS)
    @Environment(\.sideBarEdge) private var sideBarEdge
    @Environment(\.verticalSizeClass) private var verticalSizeClass
    @State private var sideBarRoom = CGSize.zero
    @State private var cameraBelow: CGFloat?
    #endif

    var body: some View {
        sheet
            .overlay {
                if model.finished {
                    SentOverlay(detail: model.sentDetail)
                        .transition(.opacity.combined(with: .scale(scale: 0.9)))
                }
            }
            .animation(.spring(duration: 0.45, bounce: 0.3), value: model.finished)
            .animation(.snappy, value: offersApp)
            .localSendPinPrompt(model.localSend.pinQuestion)
            .tint(Color("AccentColor"))
    }

    private var title: Text { Text("Send with BeamOver", comment: "Title of BeamOver's share sheet") }

    private var content: some View {
        ScrollView {
            sections {
                preview
                nearby.belowSideBar(gap: 22)
                if let problem = model.problem ?? model.unreadable {
                    Notice(symbol: "exclamationmark.triangle", text: problem)
                        .transition(.rising)
                }
                if model.warnsOfNamesake {
                    Notice(symbol: "person.crop.circle.badge.questionmark", text: L10n.namesake)
                        .transition(.rising)
                }
                if let detour = model.sender.detour {
                    DetourCard(detour: detour, model: model)
                        .transition(.rising)
                }
            }
            .padding(.horizontal, 20)
            .padding(.vertical, 12)
            .animation(.snappy, value: model.sender.detour)
            .animation(.snappy, value: model.problem)
            .animation(.snappy, value: model.warnsOfNamesake)
            .animation(.snappy, value: model.unreadable)
            .animation(.snappy, value: model.loading)
            .animation(.snappy, value: model.sender.ble.state)
            .animation(.snappy, value: model.localNetworkDenied)
        }
        #if os(iOS)
        .background {
            Color.screenBackground
                .onGeometryChange(for: CGFloat?.self) { $0.cameraBelow } action: { cameraBelow = $0 }
                .ignoresSafeArea()
        }
        #else
        .background(Color.screenBackground)
        #endif
    }

    @ViewBuilder
    private func sections(@ViewBuilder _ content: () -> some View) -> some View {
        #if os(iOS)
        let clearance = sideBarEdge == nil || cameraBelow != nil ? 0 : max(0, sideBarHeight(verticalSizeClass) - sideBarRoom.height)
        let below = sideBarEdge == nil ? .infinity : cameraBelow.map { $0 - sideBarRoom.height } ?? .infinity
        SideBarStack(spacing: 22, edge: sideBarEdge ?? .trailing, inset: sideBarRoom.width, clearance: clearance, below: below) { content() }
            .frame(maxWidth: .infinity, alignment: .leading)
        #else
        VStack(alignment: .leading, spacing: 22, content: content)
        #endif
    }

    private var offersApp: Bool { model.loading != .empty && !model.finished }

    private var openInBeamOver: some View {
        Button("Open in BeamOver", systemImage: "arrow.up.forward.app") { model.openApp() }
            .glassButton()
            .disabled(model.isHandingOver)
    }

    #if os(iOS)
    private var sheet: some View {
        NavigationStack {
            content
                .navigationTitle(title)
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button("Cancel", role: .cancel) { model.cancel() }
                    }
                    // Lying down, a button at the bottom would lie over the devices.
                    if offersApp && verticalSizeClass == .compact {
                        ToolbarItem(placement: .primaryAction) {
                            Button("Open in BeamOver") { model.openApp() }.disabled(model.isHandingOver)
                        }
                    }
                }
                .safeAreaInset(edge: .bottom) {
                    if offersApp && verticalSizeClass != .compact { openInBeamOver.padding(.bottom, 8).bottomBar() }
                }
                .underSideBar(sideBarEdge)
                .onGeometryChange(for: CGSize.self) { proxy in
                    let insets = proxy.safeAreaInsets
                    // What the clock takes below the sheet's own bar; 12 is the content's
                    // padding.
                    return CGSize(width: max(insets.leading, insets.trailing), height: proxy.frame(in: .global).minY + 12)
                } action: { sideBarRoom = $0 }
        }
    }
    #else
    private var sheet: some View {
        VStack(spacing: 0) {
            HStack {
                title.font(.headline)
                Spacer()
                Button("Cancel", role: .cancel) { model.cancel() }
                    .keyboardShortcut(.cancelAction)
            }
            .padding(.horizontal, 20)
            .padding(.vertical, 12)
            content
                .safeAreaInset(edge: .bottom) {
                    if offersApp { openInBeamOver.padding(.bottom, 12) }
                }
        }
        .frame(width: 420, height: 560)
    }
    #endif

    @ViewBuilder
    private var preview: some View {
        switch model.loading {
        case .loading:
            HStack(spacing: 12) {
                ProgressView()
                Text("Preparing …").foregroundStyle(.secondary)
            }
            .frame(maxWidth: .infinity, minHeight: 80)
            .transition(.unfolding(.opacity))
        case .empty:
            Notice(symbol: "questionmark.folder", text: String(localized: "BeamOver can't do anything with this content."))
        case .ready:
            if let content = model.content {
                ShareContentPreview(content: content)
                    .opacity(model.isHandingOver ? 0.45 : 1)
                    .overlay { if model.isHandingOver { ProgressView() } }
                    .transition(.unfolding(.opacity))
            }
        }
    }

    @ViewBuilder
    private var nearby: some View {
        // Also while the content is still being read: a tap then sends as soon as it is there.
        if model.loading != .empty {
            let targets = model.targets
            let state = model.sender.ble.state
            let bluetoothMissing = state == .poweredOff || state == .unauthorized || state == .unsupported
            VStack(alignment: .leading, spacing: 10) {
                Text("Nearby", comment: "Section title: devices in Bluetooth range").font(.title3.bold())
                switch state {
                case .poweredOff:
                    Notice(symbol: "bolt.horizontal.circle", text: String(localized: "Bluetooth is turned off. Turn it on in Control Center."))
                case .unauthorized:
                    Notice(symbol: "hand.raised", text: CBManager.authorization == .restricted
                        ? String(localized: "Bluetooth is restricted on this device, for example by Screen Time or a profile.")
                        : String(localized: "BeamOver needs access to Bluetooth. Open BeamOver to allow it."))
                case .unsupported:
                    Notice(symbol: "antenna.radiowaves.left.and.right.slash", text: String(localized: "This device doesn't support Bluetooth LE."))
                default:
                    EmptyView()
                }
                if model.localNetworkDenied {
                    Notice(symbol: "wifi.exclamationmark", text: String(localized: "BeamOver isn't allowed on the local network. Open BeamOver to allow it."))
                }
                // Devices on the network need no Bluetooth: the search goes on without it.
                if bluetoothMissing, !model.hasNetwork || model.localNetworkDenied, targets.isEmpty {
                    Label("Without Bluetooth and a local network, BeamOver can't find any devices.", systemImage: "antenna.radiowaves.left.and.right.slash")
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                        .padding(.vertical, 8)
                } else {
                    radar(targets)
                }
            }
        }
    }

    private func radar(_ targets: [ShareTarget]) -> some View {
        ZStack {
            RadarWaves()
            if targets.isEmpty {
                VStack(spacing: 6) {
                    Image(systemName: "dot.radiowaves.left.and.right")
                        .font(.title2.weight(.semibold))
                        .foregroundStyle(.tint)
                        .symbolEffect(.variableColor.iterative, options: .repeating, isActive: !reduceMotion)
                    Text("Looking for devices …").font(.headline)
                    Text("Open BeamOver on the other device.").font(.subheadline).foregroundStyle(.secondary)
                }
                .multilineTextAlignment(.center)
                .transition(.opacity)
            } else {
                FlowLayout(alignment: .center, spacing: 14, lineSpacing: 14) {
                    ForEach(targets) { target in
                        bubble(target)
                            .transition(.scale(scale: 0.6).combined(with: .opacity))
                    }
                }
                .padding(.horizontal, 8)
            }
        }
        .frame(maxWidth: .infinity, minHeight: 260)
        .animation(.snappy, value: targets)
    }

    private static func name(of target: ShareTarget) -> String {
        switch target {
        case .beamOver(let peer): peer.name
        case .localSend(let device): device.name
        case .suggested(let preselection): preselection.name
        }
    }

    private func bubble(_ target: ShareTarget) -> some View {
        let state = model.state(for: target.id)
        let sending = model.isSending
        let mine = state.map { !$0.isFinished } == true
        return Button { tap(target) } label: {
            switch target {
            case .beamOver(let peer):
                ShareBubble(peer: peer, state: state)
            case .localSend(let device):
                ShareBubble(name: device.name, badge: .localSend, state: state)
                    // Only remembered so far: confirmed within seconds or dropped.
                    .opacity(device.confirmed || mine ? 1 : 0.55)
            case .suggested(let preselection):
                ShareBubble(name: preselection.name, badge: preselection.device.isLocalSend ? .localSend : nil, state: state)
            }
        }
        .buttonStyle(.plain)
        .disabled(sending || model.finished || target.isSuggestion)
        .accessibilityHint(sending || model.finished || target.isSuggestion ? Text(verbatim: "") : Text("Sends to this device", comment: "VoiceOver hint on a device"))
        .opacity(sending && !mine ? 0.45 : 1)
        // On the avatar's corner, not under the bubble, so the bubbles don't move when it comes and
        // goes.
        .overlay(alignment: .topLeading) {
            if mine {
                BubbleCancelButton(device: Self.name(of: target)) {
                    Feedback.notify(.cancelled)
                    Task { await model.cancelSend() }
                }
                    .padding(.leading, 7)
                    .transition(.scale(scale: 0.4).combined(with: .opacity))
            }
        }
        .animation(.snappy, value: mine)
    }

    private func tap(_ target: ShareTarget) {
        Feedback.notify(.start)
        switch target {
        case .beamOver(let peer): model.send(to: peer)
        case .localSend(let device): model.send(to: device)
        case .suggested: break
        }
    }
}

private struct DetourCard: View {
    let detour: ShareDetour
    let model: ShareModel

    var body: some View {
        switch detour {
        case .needsApp(let key, let name, let reason):
            Notice(symbol: "wifi.exclamationmark",
                   text: String(localized: "\(reason) For this, BeamOver connects to \(name)’s Wi-Fi, which only works in the app.", comment: "%1$@ is a sentence saying why (ends with a period), %2$@ a device name"),
                   action: String(localized: "Send in BeamOver", comment: "Button: hands the transfer over to the BeamOver app")) { model.openApp(target: key) }
        case .airDrop(let reason):
            Notice(symbol: "wifi.slash",
                   text: String(localized: "\(reason) Between two Apple devices, AirDrop is the better choice for this.", comment: "%@ is a sentence saying why (ends with a period)"),
                   action: "AirDrop") { model.airDrop() }
        }
    }
}

private struct SentOverlay: View {
    let detail: String
    @State private var shown = false

    var body: some View {
        VStack(spacing: 14) {
            Image(systemName: "checkmark.circle.fill")
                .font(.system(size: 72))
                .symbolRenderingMode(.palette)
                .foregroundStyle(.white, .green)
                .symbolEffect(.bounce, value: shown)
            Text(detail).font(.title3.weight(.semibold))
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(.regularMaterial)
        .onAppear { shown = true }
        .accessibilityElement(children: .combine)
    }
}
