import Foundation
import CoreBluetooth
import BeamOverCore

/// Sends as far as an extension can: Bluetooth central, the shared Wi-Fi, peer-to-peer Wi-Fi. What needs a hotspot is handed over to
/// the app (`ShareDetour`).
@MainActor
@Observable
final class ShareSender {
    let ble = BleHub(serves: false)
    let lan = LanHub(serves: false)
    let identity = Identity()

    private(set) var target: String?
    private(set) var state: TransferState?
    private(set) var detour: ShareDetour?

    private var task: Task<Void, Never>?
    /// Slow enough to follow the rolling digits.
    private static let detailInterval: Double = 0.9
    @ObservationIgnored private var detailAt = Date.distantPast
    /// Takes a detour off the sheet's hands; false to show the hint instead.
    @ObservationIgnored var handOff: (ShareDetour) -> Bool = { _ in false }

    init() {
        ble.me = { [unowned self] in identity.me }
        ble.nameProvider = { [unowned self] in identity.name }
        ble.isBusy = { [unowned self] in task != nil }
        ble.isSendingTo = { [unowned self] key in task != nil && target == key }
        lan.me = { [unowned self] in identity.me }
        lan.seenOnBluetooth = { [unowned self] key in ble.peers.contains { $0.id == key } }
        lan.isSendingTo = { [unowned self] key in task != nil && target == key }
    }

    var peers: [NearbyPeer] { NearbyPeer.merged(bluetooth: ble.peers, lan: lan.peers) }

    var isSending: Bool { task != nil }

    func start() {
        ble.activate()
        lan.beginBrowsing()
    }

    func show(_ detour: ShareDetour) { self.detour = detour }

    func stop() {
        task?.cancel()
        ble.deactivate()
        lan.endBrowsing()
    }

    /// `content` may still be on its way: the link to the device is set up meanwhile.
    func send(_ content: @escaping @Sendable () async throws -> ShareContent, to peer: NearbyPeer, onSuccess: @escaping () -> Void) {
        guard task == nil else { return }
        detour = nil
        target = peer.id
        state = TransferState(phase: .connecting, detail: L10n.connecting)
        let send = PeerSend(host: self, peer: peer)
        send.update = { [weak self] in self?.show($0, to: peer.id) }
        task = Task {
            do {
                await ble.releaseForSend()  // a background name lookup must not share the radio
                try await send.run {
                    switch try await content() {
                    case .text(_, let plain, let html): .text(plain: plain, html: html)
                    case .files(let files): .files(try await OpenedFile.open(files))
                    }
                }
                Feedback.notify(.success)
                task = nil
                onSuccess()
                return
            } catch let needed as DetourNeeded {
                state = nil
                target = nil
                if !handOff(needed.detour) {
                    detour = needed.detour
                    Feedback.notify(.refused)
                }
            } catch {
                let cancelled = error is CancellationError || Task.isCancelled
                fail(cancelled ? L10n.cancelled : error.localizedDescription)
                if !cancelled { Feedback.notify(.error) }
            }
            task = nil
        }
    }

    /// Returns once the peer was told (bounded by the failure's own timeout).
    func cancel() async {
        guard let task else { return }
        task.cancel()
        if state?.isFinished == false { fail(L10n.cancelled) }
        await task.value
    }

    private func fail(_ detail: String) {
        state = TransferState(phase: .failed, detail: detail, check: state?.check.flatMap { $0.stays ? $0 : nil })
    }

    private func show(_ new: TransferState, to key: String) {
        guard target == key, state?.isFinished != true || new.isFinished else { return }
        var new = new
        if new.phase == .transferring, new.total > 0 {
            if new.done >= new.total || Date.now.timeIntervalSince(detailAt) >= Self.detailInterval {
                new.detail = L10n.percent(done: new.done, total: new.total)
                detailAt = .now
            } else if let state, state.phase == .transferring {
                new.detail = state.detail
            }
        }
        state = new
    }
}
