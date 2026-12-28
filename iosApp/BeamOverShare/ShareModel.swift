import SwiftUI
import Network
import BeamOverCore

enum ShareTarget: Identifiable, Equatable {
    case beamOver(NearbyPeer)
    case localSend(ShareLocalSend.Device)
    /// The device of a share sheet suggestion that is not in the list (yet).
    case suggested(ShareModel.Preselection)

    var isSuggestion: Bool {
        if case .suggested = self { true } else { false }
    }

    var id: String {
        switch self {
        case .beamOver(let peer): peer.id
        case .localSend(let device): device.id
        case .suggested(let preselection): preselection.device.key
        }
    }
}

@MainActor
@Observable
final class ShareModel {
    enum Loading: Equatable {
        case loading
        case ready
        case empty
    }

    enum Outcome {
        case sent
        case cancelled
        case openApp(target: String?)
        case airDrop([URL])
    }

    /// Picked before the sheet opened (a suggestion) or tapped while only remembered: sent to as soon as it
    /// shows up.
    struct Preselection: Equatable {
        let device: SuggestedDevice
        let name: String
        /// Searched for long enough without finding it.
        var missing = false
    }

    private(set) var loading = Loading.loading
    private(set) var content: ShareContent?
    private(set) var finished = false
    private(set) var isHandingOver = false
    private(set) var problem: String?
    /// Why one of several shared files cannot be read; nothing is sent without it.
    var unreadable: String? { if case .files(let files) = content { files.lazy.compactMap(\.problem).first } else { nil } }
    private(set) var preselection: Preselection?
    private(set) var hasNetwork = true
    private(set) var localNetworkDenied = false
    let sender = ShareSender()
    let localSend = ShareLocalSend()
    #if os(macOS)
    let handOff = ShareHandOff()
    #endif

    @ObservationIgnored var onFinish: (Outcome) -> Void = { _ in }
    @ObservationIgnored private var collecting: Task<ShareContent?, Error>?
    @ObservationIgnored private var folder: ShareInbox.Folder?
    @ObservationIgnored private var closed = false
    @ObservationIgnored private var watch: Task<Void, Never>?
    @ObservationIgnored private var opening: Task<Void, Never>?
    @ObservationIgnored private let monitor = NWPathMonitor()
    @ObservationIgnored private var permission: Task<Void, Never>?

    /// Bluetooth finds a device within a few seconds, a LocalSend scan round takes about three.
    private static let searchTime: Double = 15

    init() {
        #if os(macOS)
        // The app takes over a send that needs a join, so routes are planned with what the app can do.
        Identity.canJoin = { ShareDelegation.appCanJoin }
        sender.handOff = { [weak self] detour in self?.handOver(detour) ?? false }
        #endif
    }

    var isSending: Bool {
        if isHandingOver { return true }
        #if os(macOS)
        if handOff.isActive { return true }
        #endif
        return sender.isSending || localSend.isSending
    }

    /// A LocalSend device that is also a listed BeamOver device is left out: BeamOver has the better
    /// routes.
    var targets: [ShareTarget] {
        let peers = sender.peers
        let others = withoutBeamOverTwins(localSend.devices, besides: peers) {
            LocalSendCandidate(id: $0.id, name: $0.name, address: $0.address, beamOverId: $0.beamOverId)
        }
        var list = peers.map(ShareTarget.beamOver) + others.map(ShareTarget.localSend)
        if let preselection, !list.contains(where: { $0.id == preselection.device.key }) {
            list.insert(.suggested(preselection), at: 0)
        }
        return list
    }

    func state(for id: String) -> TransferState? {
        #if os(macOS)
        if handOff.target == id { return handOff.state }
        #endif
        if sender.target == id { return sender.state }
        if localSend.target == id { return localSend.state }
        if let preselection, preselection.device.key == id {
            return preselection.missing ? TransferState(phase: .failed, detail: String(localized: "Not found", comment: "A suggested device did not show up"))
                : TransferState(phase: .connecting, detail: String(localized: "Searching …", comment: "Looking for a suggested device"))
        }
        return nil
    }

    /// The sheet sends to a device we don't know, under the name of one we do.
    var warnsOfNamesake: Bool {
        #if os(macOS)
        if handOff.state?.check?.isNamesake == true { return true }
        #endif
        return sender.state?.check?.isNamesake == true
    }

    var sentDetail: String {
        #if os(macOS)
        if let state = handOff.state, state.phase == .done { return state.detail }
        #endif
        return (sender.state ?? localSend.state)?.detail ?? L10n.sent
    }

    func load(_ items: [NSExtensionItem]) async {
        sender.start()
        localSend.start(alias: sender.identity.name)
        monitor.pathUpdateHandler = { [weak self] _ in Task { @MainActor in self?.networkChanged() } }
        monitor.start(queue: .main)
        let folder: ShareInbox.Folder
        do {
            folder = try ShareInbox.makeFolder()
        } catch {
            beamOverLog.error("Share: no inbox folder: \(String(describing: error), privacy: .public)")
            loading = .empty
            return
        }
        self.folder = folder
        let collecting = Task.detached(priority: .userInitiated) { () async throws -> ShareContent? in await ShareCollector.collect(items, into: folder) }
        self.collecting = collecting
        // Devices are looked for, and sent to, while the content is still being read.
        if preselection != nil { watchPreselection() }
        content = try? await collecting.value
        loading = content == nil ? .empty : .ready
        if loading == .empty, !isSending { stopSearching() }
    }

    private func networkChanged() {
        guard !closed else { return }
        let now = !Interfaces.wifiNetworks().isEmpty
        if now != hasNetwork { hasNetwork = now }
        localSend.networkChanged()
        permission?.cancel()
        permission = Task {
            while !Task.isCancelled {
                // Unclear (nil) changes nothing, but without a network there is nothing to
                // allow.
                let denied = await LocalNetworkPermission.isDenied() ?? (hasNetwork && localNetworkDenied)
                guard !Task.isCancelled else { return }
                if localNetworkDenied, !denied, hasNetwork {
                    // What was looked for before was refused.
                    sender.lan.recheckNow()
                    localSend.search()
                }
                localNetworkDenied = denied
                guard denied else { return }
                // iOS also says "denied" while its question is on the screen.
                try? await Task.sleep(for: .seconds(3))
            }
        }
    }

    private nonisolated static func ready(_ collecting: Task<ShareContent?, Error>) async throws -> ShareContent {
        guard let content = try await collecting.valueOrCancellation() else { throw BeamOverError(String(localized: "BeamOver can't do anything with this content.")) }
        return content
    }

    func send(to peer: NearbyPeer) {
        guard let collecting, loading != .empty, !finished, !isSending else { return }
        stopSearching()
        sender.send({ try await Self.ready(collecting) }, to: peer) { [weak self] in self?.sent() }
    }

    func send(to device: ShareLocalSend.Device) {
        guard device.confirmed else { return preselect(.localSend(fingerprint: device.fingerprint), name: device.name) }
        guard let collecting, loading != .empty, !finished, !isSending else { return }
        stopSearching()
        localSend.send({ try await Self.ready(collecting) }, to: device) { [weak self] in self?.sent() }
    }

    func preselect(_ device: SuggestedDevice, name: String) {
        guard !isSending, !finished, loading != .empty else { return }
        preselection = Preselection(device: device, name: name)
        shareLog.info("Looking for \(device.key, privacy: .public) \(name, privacy: .public)")
        if collecting != nil { watchPreselection() }
    }

    func cancelSend() async {
        stopSearching()
        await sender.cancel()
        await localSend.cancel()
        #if os(macOS)
        await handOff.cancel()
        #endif
    }

    #if os(macOS)
    private func handOver(_ detour: ShareDetour) -> Bool {
        guard case .needsApp(let key, _, _) = detour, let collecting, !finished else { return false }
        handOff.start(to: key, folder: { try await ShareCollector.handOver(try await Self.ready(collecting), target: key, delegation: $0) }) { [weak self] outcome in
            guard let self else { return }
            switch outcome {
            case .sent: sent()
            case .failed: break
            case .unreachable: sender.show(detour)
            }
        }
        return true
    }
    #endif

    private func sent() {
        finished = true
        Task {
            // Long enough to see the check mark.
            try? await Task.sleep(for: .seconds(1.2))
            close(.sent)
        }
    }

    /// A device that turns up after `searchTime` is only listed: a send starting so late would surprise.
    private func watchPreselection() {
        watch?.cancel()
        let deadline = Date().addingTimeInterval(Self.searchTime)
        watch = Task {
            while !Task.isCancelled, let wanted = preselection {
                if let start = sendAction(for: wanted) {
                    if wanted.missing {
                        preselection = nil
                    } else {
                        shareLog.info("Found \(wanted.device.key, privacy: .public), sending")
                        start()
                    }
                    return
                }
                if !wanted.missing, Date() >= deadline {
                    shareLog.info("\(wanted.device.key, privacy: .public) not found")
                    preselection?.missing = true
                    Feedback.notify(.error)
                }
                try? await Task.sleep(for: .milliseconds(250))
            }
        }
    }

    private func sendAction(for wanted: Preselection) -> (() -> Void)? {
        let peers = sender.peers
        switch wanted.device {
        case .beamOver(let key):
            guard let peer = peers.first(where: { $0.id == key }) else { return nil }
            return { self.send(to: peer) }
        case .localSend(let fingerprint):
            guard let device = localSend.devices.first(where: { $0.fingerprint == fingerprint && $0.confirmed }) else { return nil }
            // Never by its name alone: two people's iPads are both called "iPad".
            let key = PeerDirectory.shared.keyOf(id: device.beamOverId)
            let same = peers.first { peer in
                if let key { return peer.idKey == key }
                return !device.address.isEmpty && peer.addresses.contains { Ipv4.shared.addressOf(network: $0) == device.address }
            }
            if let same { return { self.send(to: same) } }
            return { self.send(to: device) }
        }
    }

    private func stopSearching() {
        watch?.cancel()
        watch = nil
        preselection = nil
    }

    func cancel() {
        Task {
            opening?.cancel()
            await cancelSend()
            close(.cancelled)
        }
    }

    func openApp(target: String? = nil) {
        guard let collecting, !isHandingOver, !finished else { return }
        isHandingOver = true
        problem = nil
        opening = Task {
            defer { isHandingOver = false }
            await cancelSend()
            guard !finished else { return }  // the send was through before the cancel reached it
            do {
                let folder = try await ShareCollector.handOver(try await Self.ready(collecting), target: target)
                guard !closed, !Task.isCancelled else { return folder.remove() }
                close(.openApp(target: target))
            } catch {
                beamOverLog.error("Share: hand-over failed: \(String(describing: error), privacy: .public)")
                if !(error is CancellationError) { problem = error.localizedDescription }
            }
        }
    }

    func airDrop() {
        guard case .files(let files) = content else { return }
        onFinish(.airDrop(files.map(\.url)))
    }

    /// The folder stays, as AirDrop may still read the files; `ShareInbox.makeFolder` removes it later.
    func airDropSent() {
        folder = nil
        close(.sent)
    }

    private func close(_ outcome: Outcome) {
        guard !closed else { return }
        closed = true
        watch?.cancel()
        permission?.cancel()
        monitor.cancel()
        collecting?.cancel()
        sender.stop()
        localSend.stop()
        folder?.remove()
        onFinish(outcome)
    }
}
