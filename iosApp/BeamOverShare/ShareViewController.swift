import UIKit
import SwiftUI
import Intents

final class ShareViewController: UIViewController {
    private let model = ShareModel()

    override func viewDidLoad() {
        super.viewDidLoad()
        let host = UIHostingController(rootView: ShareView(model: model))
        addChild(host)
        host.view.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(host.view)
        // The app that shares would pass its own tint on to this sheet.
        host.view.tintColor = UIColor(named: "AccentColor")
        NSLayoutConstraint.activate([
            host.view.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            host.view.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            host.view.topAnchor.constraint(equalTo: view.topAnchor),
            host.view.bottomAnchor.constraint(equalTo: view.bottomAnchor),
        ])
        host.didMove(toParent: self)

        Feedback.inFront = true
        for (name, inFront) in [(Notification.Name.NSExtensionHostWillEnterForeground, true), (.NSExtensionHostDidEnterBackground, false)] {
            NotificationCenter.default.addObserver(forName: name, object: nil, queue: .main) { _ in
                MainActor.assumeIsolated { Feedback.inFront = inFront }
            }
        }

        model.onFinish = { [weak self] outcome in self?.finish(outcome) }
        if let intent = extensionContext?.intent as? INSendMessageIntent, let picked = ShareSuggestions.device(from: intent) {
            model.preselect(picked.device, name: picked.name)
        }
        let items = extensionContext?.inputItems as? [NSExtensionItem] ?? []
        Task { await model.load(items) }
    }

    /// Swiped down instead of "Cancel": the same end. Does nothing after any other end.
    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        if presentedViewController == nil { model.cancel() }
    }

    private func finish(_ outcome: ShareModel.Outcome) {
        switch outcome {
        case .sent:
            extensionContext?.completeRequest(returningItems: nil)
        case .cancelled:
            extensionContext?.cancelRequest(withError: CocoaError(.userCancelled))
        case .openApp:
            openApp()
            extensionContext?.completeRequest(returningItems: nil)
        case .airDrop(let urls):
            presentAirDrop(urls)
        }
    }

    /// The system share sheet, trimmed to AirDrop as far as iOS allows.
    private func presentAirDrop(_ urls: [URL]) {
        let activity = UIActivityViewController(activityItems: urls, applicationActivities: nil)
        activity.excludedActivityTypes = [
            .message, .mail, .print, .copyToPasteboard, .assignToContact, .saveToCameraRoll, .addToReadingList,
            .openInIBooks, .markupAsPDF, .sharePlay, .collaborationInviteWithLink, .collaborationCopyLink, .addToHomeScreen,
            .postToFacebook, .postToTwitter, .postToWeibo, .postToTencentWeibo, .postToFlickr, .postToVimeo,
        ]
        activity.completionWithItemsHandler = { [weak self] _, completed, _, _ in
            if completed { self?.model.airDropSent() }
        }
        if let popover = activity.popoverPresentationController {
            popover.sourceView = view
            popover.sourceRect = CGRect(x: view.bounds.midX, y: view.bounds.midY, width: 0, height: 0)
            popover.permittedArrowDirections = []
        }
        present(activity, animated: true)
    }

    /// Extensions may not call UIApplication.open directly: walk the responder chain to the hosting
    /// UIApplication and invoke `openURL:options:completionHandler:` dynamically.
    private func openApp() {
        let selector = NSSelectorFromString("openURL:options:completionHandler:")
        var responder: UIResponder? = self
        while let current = responder {
            if let application = current as? UIApplication, application.responds(to: selector) {
                typealias OpenURL = @convention(c) (AnyObject, Selector, NSURL, NSDictionary, Any?) -> Void
                let implementation = application.method(for: selector)
                let open = unsafeBitCast(implementation, to: OpenURL.self)
                open(application, selector, ShareInbox.openURL as NSURL, NSDictionary(), nil)
                return
            }
            responder = current.next
        }
    }
}
