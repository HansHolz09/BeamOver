import SwiftUI

/// What arrives or asks to be accepted, over BeamOver and LocalSend.
struct IncomingCards: View {
    let dust: DustStage
    @Environment(BeamOverEngine.self) private var engine

    var body: some View {
        ForEach(engine.cards) { card in
            IncomingCard(card: card,
                         onAnswer: { answer in leaving(card.id, answer) { engine.answer(sessionId: card.id, answer) } },
                         onCancel: { engine.cancelReceive(sessionId: card.id) })
                .dustItem(.card(card.id))
                .transition(.card)
        }
        ForEach(engine.localSend.cards) { card in
            IncomingCard(card: card,
                         onAnswer: { answer in leaving(card.id, answer) { engine.localSend.answer(sessionId: card.id, answer) } },
                         onCancel: { engine.localSend.cancelReceive(sessionId: card.id) })
                .dustItem(.card(card.id))
                .transition(.card)
        }
    }

    private func leaving(_ card: String, _ answer: IncomingAnswer, then answering: @escaping () -> Void) {
        if answer.removesCard { dust.leave([.card(card)], then: answering) } else { answering() }
    }
}
