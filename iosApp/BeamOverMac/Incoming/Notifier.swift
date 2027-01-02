import AppKit
import UserNotifications
import BeamOverCore

/// User notifications while BeamOver's window is not in front. A notification's identifier is the offer's (or
/// text's) id, so an offer that ends takes its notification with it and the saved files replace it. Asks for
/// permission once, at the first item that arrives without the window in front.
@MainActor
@Observable
final class Notifier: NSObject {
    enum Permission {
        case unknown
        case notAsked
        case allowed
        /// Denied, or allowed without banners and alerts.
        case off
    }

    private(set) var permission = Permission.unknown

    @ObservationIgnored var showMainWindow: () -> Void = {}

    @ObservationIgnored private let engine: BeamOverEngine
    @ObservationIgnored private let presenter: IncomingPresenter
    @ObservationIgnored private let center = UNUserNotificationCenter.current()
    @ObservationIgnored private var posted: Set<String> = []

    private static let askedKey = "notificationsAsked"
    private static let maxText = 1_000

    private enum Category {
        static let offer = "offer"
        static let text = "text"
        static let files = "files"
    }

    private enum Action {
        static let accept = "accept"
        static let decline = "decline"
        static let copy = "copy"
        static let reveal = "reveal"
    }

    private enum Key {
        static let paths = "paths"
    }

    init(engine: BeamOverEngine, presenter: IncomingPresenter) {
        self.engine = engine
        self.presenter = presenter
        super.init()
        // Set before launch finishes, so a click that launched BeamOver still arrives here.
        center.delegate = self
        center.setNotificationCategories([
            UNNotificationCategory(identifier: Category.offer, actions: [
                UNNotificationAction(identifier: Action.accept, title: String(localized: "Accept"), options: .authenticationRequired),
                UNNotificationAction(identifier: Action.decline, title: String(localized: "Decline"), options: .destructive),
            ], intentIdentifiers: []),
            UNNotificationCategory(identifier: Category.text, actions: [
                UNNotificationAction(identifier: Action.copy, title: String(localized: "Copy"), options: .authenticationRequired),
            ], intentIdentifiers: []),
            UNNotificationCategory(identifier: Category.files, actions: [
                UNNotificationAction(identifier: Action.reveal, title: String(localized: "Show in Finder")),
            ], intentIdentifiers: []),
        ])
        presenter.add(self)
    }

    func refresh() {
        Task {
            let settings = await center.notificationSettings()
            let permission: Permission = switch settings.authorizationStatus {
            case .notDetermined: .notAsked
            case .authorized, .provisional, .ephemeral: settings.alertStyle == .none ? .off : .allowed
            default: .off
            }
            guard permission != self.permission else { return }
            self.permission = permission
            presenter.notificationsShowIncoming = permission == .allowed
        }
    }

    @discardableResult
    func ask() async -> Bool {
        UserDefaults.standard.set(true, forKey: Self.askedKey)
        do {
            let granted = try await center.requestAuthorization(options: [.alert, .sound])
            beamOverLog.info("Notifications \(granted ? "allowed" : "not allowed", privacy: .public)")
        } catch {
            beamOverLog.error("Notifications: asking failed: \(error.localizedDescription, privacy: .public)")
        }
        refresh()
        let settings = await center.notificationSettings()
        return settings.authorizationStatus == .authorized
    }

    /// Offers end with the app; their notifications must not outlive it.
    func removeOffers() {
        center.removeDeliveredNotifications(withIdentifiers: Array(posted))
        posted.removeAll()
    }

    private func post(_ request: @escaping () -> UNNotificationRequest?) {
        guard !IncomingPresenter.mainWindowInFront else { return }
        switch permission {
        case .allowed:
            if let request = request() { add(request) }
        case .notAsked where !UserDefaults.standard.bool(forKey: Self.askedKey):
            // Right away, so items arriving while the question is open do not ask again.
            UserDefaults.standard.set(true, forKey: Self.askedKey)
            Task {
                guard await ask(), !IncomingPresenter.mainWindowInFront, let request = request() else { return }
                add(request)
            }
        default:
            break
        }
    }

    private func add(_ request: UNNotificationRequest) {
        if request.content.categoryIdentifier == Category.offer { posted.insert(request.identifier) }
        center.add(request) { error in
            if let error { beamOverLog.error("Notification not posted: \(error.localizedDescription, privacy: .public)") }
        }
    }

    private func offerRequest(_ offer: PendingOffer) -> UNNotificationRequest? {
        // Answered or gone while permission was asked.
        guard let transfer = presenter.pending.first(where: { $0.id == offer.id })?.transfer else { return nil }
        let content = UNMutableNotificationContent()
        content.body = String(localized: "\(transfer.from) wants to send \(transfer.title) (\(L10n.bytes(transfer.totalSize)))",
                              comment: "%1$@ device name, %2$@ a file name or “3 files”, %3$@ the total size")
        if let check = transfer.state.check {
            content.body += "\n" + L10n.code(check.code)
            if check.isNamesake { content.body += "\n" + L10n.namesake }
        } else if let note = transfer.state.note {
            content.body += "\n" + note
        }
        content.categoryIdentifier = Category.offer
        content.sound = transfer.isQuiet ? nil : .default
        return UNNotificationRequest(identifier: offer.id, content: content, trigger: nil)
    }

    private func respond(id: String, category: String, action: String, paths: [String]) {
        switch action {
        case Action.accept:
            presenter.answer(id, .accept)
        case Action.decline:
            presenter.answer(id, .decline)
        case Action.copy:
            if let plain = engine.history.items.first(where: { $0.id == id })?.plain { RichTextBridge.copy(plain: plain, html: nil) }
        case Action.reveal:
            FileActions.reveal(paths.map { URL(fileURLWithPath: $0) })
        case UNNotificationDefaultActionIdentifier:
            if category == Category.text, let item = engine.history.items.first(where: { $0.id == id }) {
                engine.arrivedText = item
            }
            showMainWindow()
        default:
            break
        }
    }
}

extension Notifier: IncomingListener {
    func offerArrived(_ offer: PendingOffer) {
        post { [weak self] in self?.offerRequest(offer) }
    }

    func offerEnded(_ id: String) {
        posted.remove(id)
        center.removeDeliveredNotifications(withIdentifiers: [id])
        center.removePendingNotificationRequests(withIdentifiers: [id])
    }

    func textArrived(_ item: ReceivedItem) {
        post {
            let content = UNMutableNotificationContent()
            content.title = String(localized: "From \(item.from)", comment: "Title of a received text; %@ is the sender's device name")
            content.body = String((item.plain ?? "").prefix(Self.maxText))
            content.categoryIdentifier = Category.text
            content.sound = .default
            return UNNotificationRequest(identifier: item.id, content: content, trigger: nil)
        }
    }

    func filesArrived(_ item: ReceivedItem) {
        post {
            let content = UNMutableNotificationContent()
            content.title = String(localized: "From \(item.from)", comment: "Title of a received text; %@ is the sender's device name")
            let what = item.files.count == 1 ? item.files[0].name : L10n.files(item.files.count)
            content.body = "\(what)\n\(L10n.savedInFiles)"
            content.categoryIdentifier = Category.files
            content.userInfo = [Key.paths: item.files.map(\.url.path)]
            // Same id as the offer: replaces its notification.
            return UNNotificationRequest(identifier: item.id, content: content, trigger: nil)
        }
    }

    func noRoom(_ transfer: IncomingTransfer) {
        post {
            let content = UNMutableNotificationContent()
            content.title = String(localized: "From \(transfer.from)", comment: "Title of a received text; %@ is the sender's device name")
            content.body = "\(transfer.title)\n\(L10n.text(FailureCode.noSpace))"
            content.sound = .default
            // Same id as the offer: replaces its notification.
            return UNNotificationRequest(identifier: transfer.id, content: content, trigger: nil)
        }
    }

    func entriesRemoved(_ ids: Set<String>) {
        center.removeDeliveredNotifications(withIdentifiers: Array(ids))
    }

    func windowsChanged(inFront: Bool) {
        if inFront {
            removeOffers()
        } else {
            for offer in presenter.pending where !posted.contains(offer.id) { offerArrived(offer) }
        }
    }
}

extension Notifier: UNUserNotificationCenterDelegate {
    /// BeamOver only posts while its window is not in front, so a notification is always worth a banner.
    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification) async -> UNNotificationPresentationOptions {
        [.banner, .list, .sound]
    }

    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter, didReceive response: UNNotificationResponse) async {
        let request = response.notification.request
        let id = request.identifier
        let category = request.content.categoryIdentifier
        let action = response.actionIdentifier
        let paths = request.content.userInfo[Key.paths] as? [String] ?? []
        await MainActor.run {
            respond(id: id, category: category, action: action, paths: paths)
        }
    }
}
