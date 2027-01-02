import SwiftUI
import BeamOverCore
#if os(iOS)
import UIKit
#else
import AppKit
#endif

struct AirDropHintSheet: View {
    let hint: AirDropHint
    /// Half of a folded iPhone Duo is too low for it.
    var tall = false
    @Environment(\.dismiss) private var dismiss
    #if os(iOS)
    @State private var sharing = false
    #endif

    private var summary: String {
        let size = L10n.bytes(hint.files.reduce(0) { $0 + $1.size })
        return "\(hint.files.count == 1 ? hint.files[0].name : L10n.files(hint.files.count)) · \(size)"
    }

    var body: some View {
        VStack(spacing: 18) {
            // Never shortened: where the sheet is low, the symbol goes first, then the text
            // scrolls.
            ViewThatFits(in: .vertical) {
                VStack(spacing: 18) {
                    Image(systemName: "wifi.exclamationmark")
                        .font(.system(size: 44, weight: .semibold))
                        .foregroundStyle(.tint)
                        .bouncesOnce()
                        .padding(.top, 8)
                    explanation
                }
                explanation
                ScrollView { explanation }
            }
            Label { Text(verbatim: summary) } icon: { Image(systemName: "doc.on.doc") }
                .font(.footnote)
                .lineLimit(1)
                .truncationMode(.middle)
                .padding(.horizontal, 14).padding(.vertical, 8)
                .background(Color.fieldBackground, in: .capsule)
            VStack(spacing: 10) {
                Button { share() } label: {
                    Label("Send with AirDrop", systemImage: "square.and.arrow.up")
                        .frame(maxWidth: .infinity)
                }
                .buttonStyle(.prominent)
                #if os(iOS)
                // The share sheet anchors here (popover on iPad).
                .background(AirDropPresenter(isPresented: $sharing, urls: hint.files.map(\.url)) { sent in
                    if sent { dismiss() }
                })
                #endif
                Button("Cancel") { dismiss() }
                    .glassButton()
            }
            .controlSize(.large)
        }
        .padding(24)
        .presentationDetents(tall ? [.large] : [.medium, .large])
        #if os(macOS)
        .frame(width: 420)
        #endif
    }

    private var explanation: some View {
        VStack(spacing: 8) {
            Text("Better Send with AirDrop").font(.title3.bold())
            sentence
                .font(.subheadline)
                .foregroundStyle(.secondary)
                .multilineTextAlignment(.center)
        }
    }

    private var sentence: Text {
        if hint.triedDirect {
            Text("\(hint.reason) Connecting the two devices directly didn't work either. Check that Wi-Fi is on for both, or use AirDrop – choose \(hint.peerName) there.", comment: "%1$@ is a sentence saying why (ends with a period), %2$@ the device name")
        } else {
            Text("\(hint.reason) A direct connection needs Wi-Fi turned on and BeamOver open on both devices. Or use AirDrop – choose \(hint.peerName) there.", comment: "%1$@ is a sentence saying why (ends with a period), %2$@ the device name")
        }
    }

    private func share() {
        #if os(iOS)
        sharing = true
        #else
        AirDropSender.send(hint.files.map(\.url)) { sent in
            if sent { dismiss() }
        }
        #endif
    }
}

#if os(macOS)
@MainActor
private final class AirDropSender: NSObject, NSSharingServiceDelegate {
    /// The service keeps its delegate only weakly.
    private static var current: AirDropSender?
    /// Files picked in an open panel stay readable only inside their security scope.
    private let scoped: [URL]
    private let onFinish: (Bool) -> Void

    private init(urls: [URL], onFinish: @escaping (Bool) -> Void) {
        scoped = urls.filter { $0.startAccessingSecurityScopedResource() }
        self.onFinish = onFinish
    }

    static func send(_ urls: [URL], onFinish: @escaping (Bool) -> Void) {
        guard let service = NSSharingService(named: .sendViaAirDrop), service.canPerform(withItems: urls) else { return onFinish(false) }
        let sender = AirDropSender(urls: urls, onFinish: onFinish)
        current = sender
        service.delegate = sender
        service.perform(withItems: urls)
    }

    nonisolated func sharingService(_ sharingService: NSSharingService, didShareItems items: [Any]) {
        MainActor.assumeIsolated { finish(true) }
    }

    nonisolated func sharingService(_ sharingService: NSSharingService, didFailToShareItems items: [Any], error: Error) {
        MainActor.assumeIsolated { finish(false) }
    }

    private func finish(_ sent: Bool) {
        scoped.forEach { $0.stopAccessingSecurityScopedResource() }
        Self.current = nil
        onFinish(sent)
    }
}
#endif

#if os(iOS)
private struct AirDropPresenter: UIViewControllerRepresentable {
    @Binding var isPresented: Bool
    let urls: [URL]
    let onFinish: (Bool) -> Void

    /// Share extensions of other apps cannot be hidden.
    private static let excluded: [UIActivity.ActivityType] = [
        .addToReadingList, .assignToContact, .copyToPasteboard, .mail, .markupAsPDF, .message, .openInIBooks,
        .postToFacebook, .postToFlickr, .postToTencentWeibo, .postToTwitter, .postToVimeo, .postToWeibo,
        .print, .saveToCameraRoll, .sharePlay, .collaborationCopyLink, .collaborationInviteWithLink,
    ]

    final class Coordinator { var presenting = false }

    func makeCoordinator() -> Coordinator { Coordinator() }
    func makeUIViewController(context: Context) -> UIViewController { UIViewController() }

    func updateUIViewController(_ controller: UIViewController, context: Context) {
        guard isPresented, !context.coordinator.presenting else { return }
        context.coordinator.presenting = true
        // Files picked in the Files app stay readable only inside a security scope.
        let scoped = urls.filter { $0.startAccessingSecurityScopedResource() }
        let activity = UIActivityViewController(activityItems: urls, applicationActivities: nil)
        activity.excludedActivityTypes = Self.excluded
        activity.popoverPresentationController?.sourceView = controller.view
        activity.popoverPresentationController?.sourceRect = controller.view.bounds
        let binding = $isPresented
        let coordinator = context.coordinator
        activity.completionWithItemsHandler = { _, completed, _, _ in
            scoped.forEach { $0.stopAccessingSecurityScopedResource() }
            coordinator.presenting = false
            binding.wrappedValue = false
            onFinish(completed)
        }
        // Not from within a view update.
        DispatchQueue.main.async { controller.present(activity, animated: true) }
    }
}
#endif

private extension View {
    @ViewBuilder
    func bouncesOnce() -> some View {
        if #available(iOS 18.0, macOS 15.0, *) { symbolEffect(.bounce, options: .nonRepeating) } else { self }
    }
}
