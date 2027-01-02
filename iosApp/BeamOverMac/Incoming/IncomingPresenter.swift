import AppKit
import SwiftUI

struct PendingOffer: Identifiable, Equatable {
    enum Source { case beamOver, localSend }

    let transfer: IncomingTransfer
    let source: Source
    var id: String { transfer.id }
}

@MainActor
protocol IncomingListener: AnyObject {
    func offerArrived(_ offer: PendingOffer)
    func offerEnded(_ id: String)
    func textArrived(_ item: ReceivedItem)
    /// Also after a partial transfer.
    func filesArrived(_ item: ReceivedItem)
    /// Refused because it would not fit on the disk.
    func noRoom(_ transfer: IncomingTransfer)
    /// From the history.
    func entriesRemoved(_ ids: Set<String>)
    func windowsChanged(inFront: Bool)
}

/// Makes sure offers and texts are seen: in the main window when it is in front, otherwise as user
/// notifications or, where those are not allowed, in a floating panel.
@MainActor
final class IncomingPresenter {
    private let engine: BeamOverEngine
    private let panel: IncomingPanel
    private var listeners: [IncomingListener] = []
    /// With the code shown for each: another connection of the sender brings another one.
    private var known: [String: PeerCheck?] = [:]
    private var lastText: String?
    private var lastNoRoom: String?
    /// Entries already seen, so only new ones count as arrivals.
    private var history: Set<String> = []

    /// The floating panel then stays away, so nothing appears twice.
    var notificationsShowIncoming = false {
        didSet {
            panel.notificationsShown = notificationsShowIncoming
            windowsChanged()
        }
    }

    init(engine: BeamOverEngine) {
        self.engine = engine
        panel = IncomingPanel()
        panel.answer = { [unowned self] id, answer in self.answer(id, answer) }
        listeners.append(panel)
    }

    func add(_ listener: IncomingListener) { listeners.append(listener) }

    var pending: [PendingOffer] {
        engine.cards.filter { $0.phase == .ask }.map { PendingOffer(transfer: $0.value, source: .beamOver) }
            + engine.localSend.cards.filter { $0.phase == .ask }.map { PendingOffer(transfer: $0.value, source: .localSend) }
    }

    func start() {
        history = Set(engine.history.items.map(\.id))
        observe()
    }

    func answer(_ id: String, _ answer: IncomingAnswer) {
        guard let offer = pending.first(where: { $0.id == id }) else { return }
        switch offer.source {
        case .beamOver: engine.answer(sessionId: id, answer)
        case .localSend: engine.localSend.answer(sessionId: id, answer)
        }
    }

    func windowsChanged() {
        let inFront = Self.mainWindowInFront
        listeners.forEach { $0.windowsChanged(inFront: inFront) }
    }

    static var mainWindowInFront: Bool {
        NSApp.isActive && NSApp.windows.contains { $0.identifier?.rawValue.hasPrefix(MainWindow.id) == true && $0.isVisible && !$0.isMiniaturized }
    }

    /// Re-arms itself on every change of what it reads (Observation has no long-lived subscription).
    private func observe() {
        let (offers, text, items, noRoom) = withObservationTracking {
            (pending, engine.arrivedText, engine.history.items, engine.noRoom)
        } onChange: { [weak self] in
            Task { @MainActor in self?.observe() }
        }
        let current = Dictionary(offers.map { ($0.id, $0.transfer.state.check) }, uniquingKeysWith: { first, _ in first })
        for (id, check) in known where current[id] != .some(check) {
            listeners.forEach { $0.offerEnded(id) }
        }
        for offer in offers where known[offer.id] != .some(offer.transfer.state.check) {
            listeners.forEach { $0.offerArrived(offer) }
        }
        known = current
        if let text, text.id != lastText {
            listeners.forEach { $0.textArrived(text) }
        }
        lastText = text?.id
        if let noRoom, noRoom.id != lastNoRoom {
            listeners.forEach { $0.noRoom(noRoom) }
        }
        lastNoRoom = noRoom?.id
        for item in items where !history.contains(item.id) && !item.files.isEmpty {
            listeners.forEach { $0.filesArrived(item) }
        }
        let entries = Set(items.map(\.id))
        let removed = history.subtracting(entries)
        if !removed.isEmpty { listeners.forEach { $0.entriesRemoved(removed) } }
        history = entries
        windowsChanged()
    }
}
