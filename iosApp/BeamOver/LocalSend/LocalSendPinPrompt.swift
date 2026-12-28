import SwiftUI

struct LocalSendPinRequest: Identifiable {
    let id = UUID()
    let peerName: String
    let retry: Bool
}

@MainActor
@Observable
final class LocalSendPinQuestion {
    private(set) var request: LocalSendPinRequest?
    @ObservationIgnored private var answer: CheckedContinuation<String?, Never>?

    /// Nil if the user cancels, or the send is cancelled.
    func ask(_ name: String, retry: Bool) async -> String? {
        respond(nil) // only one question at a time
        return await withTaskCancellationHandler {
            await withCheckedContinuation { continuation in
                answer = continuation
                request = LocalSendPinRequest(peerName: name, retry: retry)
                Feedback.notify(.warning)
            }
        } onCancel: {
            Task { @MainActor [weak self] in self?.respond(nil) }
        }
    }

    func respond(_ pin: String?) {
        request = nil
        answer?.resume(returning: pin.flatMap { $0.isEmpty ? nil : $0 })
        answer = nil
    }
}

extension View {
    func localSendPinPrompt(_ question: LocalSendPinQuestion) -> some View {
        modifier(LocalSendPinPrompt(question: question))
    }
}

private struct LocalSendPinPrompt: ViewModifier {
    let question: LocalSendPinQuestion
    @State private var pin = ""

    func body(content: Content) -> some View {
        content.alert(question.request?.retry == true ? Text("Wrong PIN") : Text("PIN required"),
                      // Both buttons answer; dismissing the alert needs no answer of its own.
                      isPresented: Binding(get: { question.request != nil }, set: { _ in }),
                      presenting: question.request) { _ in
            TextField("PIN", text: $pin)
                #if os(iOS)
                .textInputAutocapitalization(.never)
                #endif
                .autocorrectionDisabled()
            Button("Cancel", role: .cancel) {
                question.respond(nil)
                pin = ""
            }
            Button("Send") {
                question.respond(pin)
                pin = ""
            }
        } message: { request in
            Text("\(request.peerName) requires a PIN.", comment: "%@ is a device name")
        }
    }
}
