import SwiftUI

struct IncomingCard: View {
    let card: Live<IncomingTransfer>
    var onAnswer: (IncomingAnswer) -> Void = { _ in }
    var onCancel: () -> Void = {}

    @State private var meter = TransferMeter()
    /// Cancel's natural width, so it can narrow to nothing, animated, when the transfer ends.
    @State private var cancelWidth: CGFloat?

    private var transfer: IncomingTransfer { card.value }
    private var asking: Bool { transfer.state.phase == .ask }
    private var size: String { L10n.bytes(transfer.totalSize) }

    private var symbol: String {
        switch transfer.state.phase {
        case .failed: "exclamationmark.triangle.fill"
        case .done: "checkmark.circle.fill"
        default: "arrow.down.circle.fill"
        }
    }

    private var tint: Color {
        switch transfer.state.phase {
        case .failed: .red
        case .done: .green
        default: .accentColor
        }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 12) {
                Image(systemName: symbol)
                    .font(.title2)
                    .foregroundStyle(tint)
                    .contentTransition(.symbolEffect(.replace))
                    .symbolEffect(.pulse, isActive: !transfer.state.isFinished)
                    .symbolEffect(.bounce, value: transfer.state.phase == .done)
                VStack(alignment: .leading, spacing: 2) {
                    if asking {
                        Text("\(transfer.from) wants to send \(transfer.title) (\(size))", comment: "%1$@ device name, %2$@ a file name or “3 files”, %3$@ the total size").font(.headline).lineLimit(4)
                        if let check = transfer.state.check {
                            CodeText(check: check).font(.subheadline.weight(.semibold))
                            Text(check.isNamesake ? L10n.namesake : L10n.compareCode).font(.footnote).foregroundStyle(.secondary)
                        } else if let note = transfer.state.note {
                            Text(note).font(.footnote).foregroundStyle(.secondary)
                        }
                    } else {
                        Text("\(transfer.from) is sending \(transfer.title)", comment: "%1$@ device name, %2$@ a file name or “3 files”").font(.headline).lineLimit(2)
                        if transfer.state.phase == .transferring && transfer.state.total > 0 {
                            TransferFigures(state: transfer.state, meter: meter)
                                .font(.subheadline).foregroundStyle(.secondary)
                                .minimumScaleFactor(0.8)
                        } else {
                            Text(verbatim: "\(size) · \(transfer.state.detail)")
                                .font(.subheadline).foregroundStyle(.secondary)
                                // One line while it runs, so status changes
                                // don't move the card; an error may need more.
                                .lineLimit(transfer.state.phase == .failed ? 3 : 1)
                                .minimumScaleFactor(0.8)
                                .contentTransition(.interpolate)
                        }
                    }
                }
            }
            if asking {
                HStack(spacing: 10) {
                    Button { onAnswer(.decline) } label: { Text("Decline").frame(maxWidth: .infinity).lineLimit(1).minimumScaleFactor(0.8).evenLabel() }
                        .glassButton()
                    Button { Feedback.notify(.start); onAnswer(.accept) } label: { Text("Accept").frame(maxWidth: .infinity).lineLimit(1).minimumScaleFactor(0.8).evenLabel() }
                        .buttonStyle(.prominent)
                    if transfer.offersOnce || transfer.canBlock { moreAnswers }
                }
                .controlSize(.large)
                .transition(.opacity.combined(with: .scale(scale: 0.95)))
            } else {
                // The button's width animates: a removed view would leave the bar to jump to
                // its new width. Its height stays, so the card keeps its own until it leaves.
                let finished = transfer.state.isFinished
                HStack(spacing: 0) {
                    TransferBar(state: transfer.state, meter: meter)
                    cancelButton
                        .padding(.leading, 12)
                        .fixedSize()
                        .onGeometryChange(for: CGFloat.self) { $0.size.width } action: { width in
                            if !finished { cancelWidth = width }
                        }
                        .frame(width: finished ? 0 : cancelWidth, alignment: .leading)
                        // Cut only at the narrowing trailing edge; until then the
                        // pressed glass may swell past the frame.
                        .mask {
                            Rectangle()
                                .padding([.vertical, .leading], -PressedGlass.room)
                                .padding(.trailing, finished ? 0 : -PressedGlass.room)
                        }
                        .opacity(finished ? 0 : 1)
                        .disabled(finished)
                        .accessibilityHidden(finished)
                }
                .transition(.opacity)
            }
        }
        .padding(16)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(tint.opacity(0.12), in: .rect(cornerRadius: Corner.card))
        .meter(meter, follows: transfer.state)
        .animation(.snappy, value: transfer.state.phase)
    }

    private var moreAnswers: some View {
        Menu {
            if transfer.offersOnce {
                Button("Accept Only This Time", systemImage: "checkmark") { Feedback.notify(.start); onAnswer(.acceptOnce) }
            }
            if transfer.canBlock {
                Button(role: .destructive) { onAnswer(.block) } label: {
                    Label { Text("Block \(transfer.from)", comment: "Menu item on an incoming offer; %@ is the sender's device name") } icon: { Image(systemName: "hand.raised") }
                }
            }
        } label: {
            Label { Text("More Options", comment: "Button beside Accept on an incoming offer; opens a menu") } icon: { Image(systemName: "ellipsis") }
                .labelStyle(.iconOnly)
                #if os(iOS)
                .frame(minHeight: 22)
                #else
                // As tall as Accept and Decline beside it.
                .frame(width: 30, height: 30)
                #endif
        }
        .glassMenu(in: .circle)
        .fixedSize()
    }

    private var cancelButton: some View {
        Button("Cancel", role: .destructive) { Feedback.notify(.cancelled); onCancel() }
            .font(.subheadline.weight(.semibold))
            .glassButton()
    }
}
