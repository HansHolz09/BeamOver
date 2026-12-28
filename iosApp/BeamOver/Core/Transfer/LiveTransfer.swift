import Foundation

/// A transfer in an object of its own, so a step of its progress re-evaluates only the view that shows it and not the whole list.
@MainActor @Observable
final class Live<Value: Equatable & Phased>: Identifiable {
    nonisolated let id: String
    private(set) var value: Value
    /// For what follows the phase alone (the lists' animations).
    private(set) var phase: Phase

    init(id: String, _ value: Value) {
        self.id = id
        self.value = value
        phase = value.phase
    }

    fileprivate func update(_ new: Value) {
        if value != new { value = new }
        if phase != new.phase { phase = new.phase }
    }
}

protocol Phased { var phase: Phase { get } }
extension TransferState: Phased {}
extension IncomingTransfer: Phased { var phase: Phase { state.phase } }

@MainActor
extension [Live<IncomingTransfer>] {
    /// The new list if a transfer came or went, else nil: the list's observers then hear nothing.
    func following(_ transfers: [IncomingTransfer]) -> Self? {
        let new = transfers.map { transfer in
            guard let card = first(where: { $0.id == transfer.id }) else { return Live(id: transfer.id, transfer) }
            card.update(transfer)
            return card
        }
        return new.map(\.id) == map(\.id) ? nil : new
    }
}

@MainActor
extension [String: Live<TransferState>] {
    func following(_ states: [String: TransferState]) -> Self? {
        var new = Self()
        for (key, state) in states {
            new[key] = self[key] ?? Live(id: key, state)
            new[key]?.update(state)
        }
        return new.keys == keys ? nil : new
    }
}
